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
		// ★ 开机自启时不会走 StartActivity，这里先把局域网地址填上，
		//   否则 AirPlay 的 mDNS 注册会因为 hostAddress 为空一直重试到失败
		initHostAddress();
		// ★ 断网 / 换网 / 有线无线切换后重新广播服务地址
		registerNetworkMonitor();
	    initCling();
	}

	/** 进程启动即确定本机地址（WiFi 或 有线），供 mDNS / SSDP / 描述地址使用 */
	private void initHostAddress() {
		try {
			InetAddress addr = getLanIpAddress();
			if (addr != null && !addr.isLoopbackAddress()) {
				inetAddress = addr;
				hostAddress = addr.getHostAddress();
				// ★ 不能调 addr.getHostName()：它会触发 DNS 反查，
				//   Application.onCreate 在主线程，StrictMode 会直接抛异常
				if (hostName == null || hostName.isEmpty()) {
					hostName = "bogon";
				}
				Log.i("NuomiCast", "LAN address ready: " + hostAddress);
			} else {
				Log.w("NuomiCast", "LAN address not ready yet (network not up?)");
			}
		} catch (Throwable t) {
			Log.w("NuomiCast", "initHostAddress failed", t);
		}
	}

	// ============ 网络变化监听 ============

	private android.net.ConnectivityManager.NetworkCallback mNetworkCallback;
	private final android.os.Handler mNetworkHandler =
			new android.os.Handler(android.os.Looper.getMainLooper());
	private Runnable mNetworkRefreshTask;

	/** 监听默认网络：断网、重连、切 WiFi/有线、IP 变化都会回调 */
	private void registerNetworkMonitor() {
		if (android.os.Build.VERSION.SDK_INT < 21) {
			return;
		}
		try {
			android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
					getSystemService(Context.CONNECTIVITY_SERVICE);
			if (cm == null) {
				return;
			}
			android.net.NetworkRequest request = new android.net.NetworkRequest.Builder()
					.addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
					.build();
			mNetworkCallback = new android.net.ConnectivityManager.NetworkCallback() {
				@Override
				public void onAvailable(android.net.Network network) {
					scheduleNetworkRefresh("onAvailable");
				}

				@Override
				public void onLost(android.net.Network network) {
					scheduleNetworkRefresh("onLost");
				}

				@Override
				public void onCapabilitiesChanged(android.net.Network network,
						android.net.NetworkCapabilities capabilities) {
					scheduleNetworkRefresh("onCapabilitiesChanged");
				}
			};
			cm.registerNetworkCallback(request, mNetworkCallback);
			Log.i("NuomiCast", "network monitor registered");
		} catch (Throwable t) {
			Log.w("NuomiCast", "registerNetworkMonitor failed", t);
		}
	}

	/** 网络回调很密集（一次切换会连发多条），合并成 1.5 秒后执行一次 */
	private void scheduleNetworkRefresh(final String reason) {
		mNetworkHandler.post(new Runnable() {
			@Override
			public void run() {
				if (mNetworkRefreshTask != null) {
					mNetworkHandler.removeCallbacks(mNetworkRefreshTask);
				}
				mNetworkRefreshTask = new Runnable() {
					@Override
					public void run() {
						applyNetworkChange(reason);
					}
				};
				mNetworkHandler.postDelayed(mNetworkRefreshTask, 1500);
			}
		});
	}

	/** 地址变了就重绑 SSDP 组播、重注册 AirPlay mDNS、重启 Cling 路由 */
	private void applyNetworkChange(String reason) {
		String oldIp = hostAddress;
		String newIp = refreshHostAddress();
		boolean ipChanged = oldIp == null || !oldIp.equals(newIp);
		Log.i("NuomiCast", "network changed (" + reason + "): "
				+ oldIp + " → " + newIp + (ipChanged ? " [IP changed]" : ""));

		if (newIp == null) {
			// 已经断网：等下一次 onAvailable 再重绑，避免绑到 127.0.0.1
			return;
		}

		// AirPlay：重新注册 _raop / _airplay
		try {
			if (!com.zxt.dlna.dmp.AirPlayService.isRunning()
					&& SettingActivity.getAirPlayOn(this)) {
				startService(new Intent(this, com.zxt.dlna.dmp.AirPlayService.class)
						.setAction(com.zxt.dlna.dmp.AirPlayService.ACTION_START));
				Log.i("NuomiCast", "AirPlayService restarted after network change");
			} else {
				com.zxt.dlna.dmp.AirPlayService.refreshMdns();
			}
		} catch (Throwable t) {
			Log.w("NuomiCast", "airplay mdns refresh failed", t);
		}

		// DLNA：SSDP 组播 socket 绑在旧网卡上，必须重开
		if (SettingActivity.getRenderOn(this)) {
			startSsdpResponder();
		}

		// Cling 的 descriptorURL / 组播也绑定在旧地址上
		if (ipChanged) {
			restartClingRouter();
		}
	}

	/** 强制重新探测局域网地址（网络切换后缓存会过期） */
	public static String refreshHostAddress() {
		hostAddress = null;
		inetAddress = null;
		try {
			InetAddress addr = getLanIpAddress();
			if (addr != null && !addr.isLoopbackAddress()) {
				inetAddress = addr;
				hostAddress = addr.getHostAddress();
				// 同上：不做 DNS 反查，避免主线程网络操作
				if (hostName == null || hostName.isEmpty()) {
					hostName = "bogon";
				}
			}
		} catch (Throwable t) {
			Log.w("NuomiCast", "refreshHostAddress failed", t);
		}
		return hostAddress;
	}

	private void restartClingRouter() {
		try {
			if (upnpService == null) {
				return;
			}
			org.fourthline.cling.transport.Router router = upnpService.get().getRouter();
			if (router == null) {
				return;
			}
			// Cling 的 enable() 会重新发现网卡和绑定地址，先 disable 才能重建
			if (router.isEnabled()) {
				router.disable();
			}
			router.enable();
			Log.i("NuomiCast", "Cling router restarted on "
					+ BaseApplication.getHostAddress());
		} catch (Throwable t) {
			Log.w("NuomiCast", "restartClingRouter failed", t);
		}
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
					if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()
							|| addr instanceof java.net.Inet6Address) {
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
		// 开机自启 / 切换网络后缓存可能为空或是旧值，这里补一次实时探测
		if (hostAddress == null || hostAddress.isEmpty()) {
			InetAddress addr = getLanIpAddress();
			if (addr != null && !addr.isLoopbackAddress()) {
				inetAddress = addr;
				hostAddress = addr.getHostAddress();
			}
		}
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
