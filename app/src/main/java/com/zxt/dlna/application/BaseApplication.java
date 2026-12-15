package com.zxt.dlna.application;

import java.net.InetAddress;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.fourthline.cling.android.AndroidUpnpService;
import org.fourthline.cling.android.AndroidUpnpServiceImpl;
import org.fourthline.cling.support.model.DIDLContent;
import org.seamless.util.logging.LoggingUtil;

import com.nostra13.universalimageloader.cache.disc.naming.Md5FileNameGenerator;
import com.nostra13.universalimageloader.core.ImageLoader;
import com.nostra13.universalimageloader.core.ImageLoaderConfiguration;
import com.nostra13.universalimageloader.core.assist.QueueProcessingType;
import com.zxt.dlna.activity.SettingActivity;
import com.zxt.dlna.dmr.ZxtMediaRenderer;
import com.zxt.dlna.util.FixedAndroidHandler;
import com.zxt.dlna.util.SimpleLogger;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.preference.PreferenceManager;
import android.util.Log;

public class BaseApplication extends Application {

    // ========== 旧字段 —— 其他 Activity 还在引用 ==========
    public static DIDLContent didl;
    public static com.zxt.dlna.dmp.DeviceItem deviceItem;
    public static com.zxt.dlna.dmp.DeviceItem dmrDeviceItem;
    public static boolean isLocalDmr = true;
    public java.util.ArrayList<com.zxt.dlna.dmp.ContentItem> listMusic;
    public java.util.ArrayList<com.zxt.dlna.dmp.ContentItem> listPhoto;
    public java.util.ArrayList<com.zxt.dlna.dmp.ContentItem> listPlayMusic = new java.util.ArrayList();
    public java.util.ArrayList<com.zxt.dlna.dmp.ContentItem> listVideo;
    public java.util.ArrayList<com.zxt.dlna.dmp.ContentItem> listcontent;
    public java.util.HashMap<String, java.util.ArrayList<com.zxt.dlna.dmp.ContentItem>> map;
    public int position;

    // ========== 新字段 ==========
	public static AndroidUpnpService upnpService;

	// 当前已注册的 MediaRenderer 实例 —— 用于改名时 unregister + re-register
	public static ZxtMediaRenderer mediaRenderer;

	public static Context mContext;

	private static InetAddress inetAddress;

	private static String hostAddress;

	private static String hostName;

	private WifiManager.MulticastLock multicastLock;
	private static com.zxt.dlna.dmr.SsdpResponder ssdpResponder;

	@Override
	public void onCreate() {
		super.onCreate();
		mContext = getApplicationContext();
	    initImageLoader(getApplicationContext());
	    initPlayerName();
	    initCling();
	}

	/**
	 * 启动 Cling UPnP 服务 + 注册 MediaRenderer（开机即就绪）
	 * 替代原来 DevicesActivity 里的 bindService —— UI 可以极简，但 DLNA 服务必须一直在
	 */
	private void initCling() {
		// Fix java.util.logging 与 Android 内置 logging 的桥接
		LoggingUtil.resetRootHandler(new FixedAndroidHandler());
		Logger.getLogger("org.teleal.cling").setLevel(Level.INFO);
		Logger.getLogger("org.fourthline.cling").setLevel(Level.INFO);

		// MulticastLock —— Android 9+ 必须拿锁才能发 UDP 组播 (SSDP)
		try {
			WifiManager wm = (WifiManager) getSystemService(WIFI_SERVICE);
			multicastLock = wm.createMulticastLock("nuomicast_dlna");
			multicastLock.setReferenceCounted(false);
			multicastLock.acquire();
			Log.i("NuomiCast", "MulticastLock acquired: " + multicastLock.isHeld());
		} catch (Throwable t) {
			Log.w("NuomiCast", "MulticastLock failed", t);
		}

		// 绑定 Cling Service
		try {
			Intent intent = new Intent(this, AndroidUpnpServiceImpl.class);
			getApplicationContext().bindService(intent, new ServiceConnection() {
				@Override
				public void onServiceConnected(ComponentName name, IBinder service) {
					upnpService = (AndroidUpnpService) service;
					Log.i("NuomiCast", "UPnP Service connected");
					SimpleLogger.log(BaseApplication.this, SimpleLogger.INFO, "DLNA", "UPnP Service 已连接");

					// 注册 MediaRenderer —— 用户不需要 DMS（媒体服务器），只注册投屏接收方
					if (SettingActivity.getRenderOn(BaseApplication.this)) {
						try {
							mediaRenderer = new ZxtMediaRenderer(1, BaseApplication.this);
							upnpService.getRegistry().addDevice(mediaRenderer.getDevice());
							String fn = mediaRenderer.getDevice().getDetails().getFriendlyName();
							Log.i("NuomiCast", "MediaRenderer registered, friendlyName=" + fn);
							SimpleLogger.log(BaseApplication.this, SimpleLogger.INFO, "DLNA",
									"MediaRenderer 已注册: " + fn);
							startSsdpResponder();
						} catch (Throwable t) {
							Log.e("NuomiCast", "MediaRenderer register failed", t);
						}
					}

					upnpService.getControlPoint().search();

					// ★ AirPlay —— 用户打开过 airplay_status 就自动启动 AirPlayService
					if (SettingActivity.getAirPlayOn(BaseApplication.this)) {
						try {
							Intent apIntent = new Intent(BaseApplication.this,
									com.zxt.dlna.dmp.AirPlayService.class);
							apIntent.setAction(com.zxt.dlna.dmp.AirPlayService.ACTION_START);
							BaseApplication.this.startService(apIntent);
							Log.i("NuomiCast", "AirPlayService auto-started");
						} catch (Throwable t) {
							Log.e("NuomiCast", "AirPlayService start failed", t);
						}
					}
				}

				@Override
				public void onServiceDisconnected(ComponentName name) {
					upnpService = null;
					if (ssdpResponder != null) {
						ssdpResponder.stop();
						ssdpResponder = null;
					}
					Log.w("NuomiCast", "UPnP Service disconnected");
				}
			}, Context.BIND_AUTO_CREATE);
		} catch (Throwable t) {
			Log.e("NuomiCast", "initCling failed", t);
		}
	}

	/**
	 * 启动自建 SSDP 响应器 —— 乐播独占 1900 时 Cling 绑不上，靠它保证仍可被发现
	 * 延迟 800ms 等 Cling Registry 给本地设备分配 descriptorURL
	 */
	private static void startSsdpResponder() {
		try {
			if (mContext == null || mediaRenderer == null) return;
			if (ssdpResponder != null) {
				ssdpResponder.stop();
				ssdpResponder = null;
			}
			final org.fourthline.cling.model.meta.Device<?, ?, ?> dev = mediaRenderer.getDevice();
			new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
				@Override
				public void run() {
					try {
						ssdpResponder = new com.zxt.dlna.dmr.SsdpResponder(mContext, upnpService, dev);
						ssdpResponder.start();
					} catch (Throwable t) {
						Log.e("NuomiCast", "startSsdpResponder failed", t);
					}
				}
			}, 800);
		} catch (Throwable t) {
			Log.e("NuomiCast", "startSsdpResponder failed", t);
		}
	}

	/**
	 * 首次启动时自动生成随机投屏名 "糯米XX" (XX = 2 位随机数)
	 */
	private void initPlayerName() {
		try {
			android.content.SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
			String current = sp.getString("player_name", null);
			if (current == null || current.isEmpty() || current.startsWith("Nuomi Cast")) {
				int suffix = 10 + (int) (Math.random() * 90);
				String newName = "糯米" + suffix;
				sp.edit().putString("player_name", newName).apply();
				Log.i("NuomiCast", "自动生成投屏名: " + newName);
			}
		} catch (Throwable t) {
			Log.w("NuomiCast", "initPlayerName failed", t);
		}
	}

	/**
	 * 用户改了 player_name 后调用：unregister 旧 → re-register 新
	 */
	public static void restartMediaRenderer(Context ctx) {
		try {
			if (upnpService == null) return;
			Log.i("NuomiCast", "restartMediaRenderer, old=" + (mediaRenderer != null));
			if (mediaRenderer != null) {
				upnpService.getRegistry().removeDevice(mediaRenderer.getDevice());
				mediaRenderer = null;
			}
			if (SettingActivity.getRenderOn(ctx)) {
				mediaRenderer = new ZxtMediaRenderer(1, ctx);
				upnpService.getRegistry().addDevice(mediaRenderer.getDevice());
				String newName = SettingActivity.getRenderName(ctx);
				Log.i("NuomiCast", "MediaRenderer 重启完成, friendlyName=" + newName);
				SimpleLogger.log(ctx, SimpleLogger.INFO, "DLNA", "MediaRenderer 重启: " + newName);
				upnpService.getControlPoint().search();
				startSsdpResponder();
			} else if (ssdpResponder != null) {
				ssdpResponder.stop();
				ssdpResponder = null;
			}
		} catch (Throwable t) {
			Log.e("NuomiCast", "restartMediaRenderer failed", t);
		}
	}

	public static Context getContext() {
		return mContext;
	}

	public static void setLocalIpAddress(InetAddress inetAddr) {
		inetAddress = inetAddr;
	}

	public static InetAddress getLocalIpAddress() {
		return inetAddress;
	}

	/**
	 * 取本机局域网 IPv4：WiFi 优先，其次有线（eth0），最后任意非回环 IPv4。
	 * 电视只插网线时 WifiManager 返回 0，旧逻辑会拼出 0.0.0.0，
	 * 导致 DLNA 描述地址 / AirPlay 服务地址全部失效。
	 */
	public static InetAddress getLanIpAddress() {
		try {
			WifiManager wifiManager = (WifiManager) mContext.getSystemService(WIFI_SERVICE);
			WifiInfo wifiInfo = wifiManager.getConnectionInfo();
			int ipAddress = wifiInfo.getIpAddress();
			if (ipAddress != 0) {
				return InetAddress.getByName(String.format(java.util.Locale.US, "%d.%d.%d.%d",
						(ipAddress & 0xff), (ipAddress >> 8 & 0xff),
						(ipAddress >> 16 & 0xff), (ipAddress >> 24 & 0xff)));
			}
		} catch (Throwable ignored) {
		}

		InetAddress fallback = null;
		try {
			for (java.net.NetworkInterface nif :
					java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
				String name = nif.getName().toLowerCase(java.util.Locale.US);
				if (!nif.isUp() || nif.isLoopback()
						|| name.startsWith("p2p") || name.startsWith("rmnet")
						|| name.startsWith("dummy") || name.startsWith("tun")) {
					continue;
				}
				for (InetAddress addr : java.util.Collections.list(nif.getInetAddresses())) {
					if (addr.isLoopbackAddress() || addr instanceof java.net.Inet6Address) {
						continue;
					}
					if (name.startsWith("eth") || name.startsWith("wlan")) {
						return addr;
					}
					if (fallback == null) {
						fallback = addr;
					}
				}
			}
		} catch (Throwable ignored) {
		}
		if (fallback != null) {
			return fallback;
		}

		try {
			InetAddress local = InetAddress.getLocalHost();
			if (local != null && !local.isLoopbackAddress()) {
				return local;
			}
		} catch (Throwable ignored) {
		}
		return null;
	}

	public static String getHostAddress() {
		return hostAddress;
	}

	public static void setHostAddress(String hostAddress) {
		BaseApplication.hostAddress = hostAddress;
	}

	public static String getHostName() {
		return hostName;
	}

	public static void setHostName(String hostName) {
		BaseApplication.hostName = hostName;
	}

	public static void initImageLoader(Context context) {
        ImageLoaderConfiguration config = new ImageLoaderConfiguration.Builder(context)
                .threadPriority(Thread.NORM_PRIORITY - 2)
                .denyCacheImageMultipleSizesInMemory()
                .discCacheFileNameGenerator(new Md5FileNameGenerator())
                .tasksProcessingOrder(QueueProcessingType.LIFO)
                .build();
        ImageLoader.getInstance().init(config);
    }
}
