package com.zxt.dlna.application;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashMap;

import org.fourthline.cling.android.AndroidUpnpService;
import org.fourthline.cling.support.model.DIDLContent;

import com.nostra13.universalimageloader.cache.disc.naming.Md5FileNameGenerator;
import com.nostra13.universalimageloader.core.ImageLoader;
import com.nostra13.universalimageloader.core.ImageLoaderConfiguration;
import com.nostra13.universalimageloader.core.assist.QueueProcessingType;
import com.zxt.dlna.activity.SettingActivity;
import com.zxt.dlna.dmp.ContentItem;
import com.zxt.dlna.dmp.DeviceItem;
import com.zxt.dlna.dmr.ZxtMediaRenderer;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.preference.PreferenceManager;

public class BaseApplication extends Application {

	public static DeviceItem deviceItem;

	public DIDLContent didl;

	public static DeviceItem dmrDeviceItem;
	
	public static boolean isLocalDmr = true;

	public ArrayList<ContentItem> listMusic;

	public ArrayList<ContentItem> listPhoto;

	public ArrayList<ContentItem> listPlayMusic = new ArrayList();

	public ArrayList<ContentItem> listVideo;

	public ArrayList<ContentItem> listcontent;

	public HashMap<String, ArrayList<ContentItem>> map;

	// public MediaUtils mediaUtils;

	public int position;

	public static AndroidUpnpService upnpService;

	// 当前已注册的 MediaRenderer 实例 —— 用于改名时 unregister + re-register
	public static ZxtMediaRenderer mediaRenderer;

	public static Context mContext;

	private static InetAddress inetAddress;

	private static String hostAddress;

	private static String hostName;

	@Override
	public void onCreate() {
		super.onCreate();
		mContext = getApplicationContext();
	    initImageLoader(getApplicationContext());
	    initPlayerName();
	}

	/**
	 * 首次启动时自动生成随机投屏名 "糯米XX" (XX = 2 位随机数)
	 * 让用户设备列表里看到的名字更友好，不会全是 "Nuomi Cast Render"
	 */
	private void initPlayerName() {
		try {
			SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
			String current = sp.getString("player_name", null);
			if (current == null || current.isEmpty() || current.startsWith("Nuomi Cast")) {
				// 未设置过 or 还是默认英文名 → 生成随机中文名
				int suffix = 10 + (int) (Math.random() * 90);
				String newName = "糯米" + suffix;
				sp.edit().putString("player_name", newName).apply();
				android.util.Log.i("NuomiCast", "自动生成投屏名: " + newName);
			}
		} catch (Throwable t) {
			android.util.Log.w("NuomiCast", "initPlayerName failed", t);
		}
	}

	/**
	 * 用户改了 player_name 后调用：unregister 旧 MediaRenderer → re-register 新名字
	 * 这样 SSDP 广播会带新的 friendlyName，其他设备重新发现就能看到新名字
	 */
	public static void restartMediaRenderer(Context ctx) {
		try {
			if (upnpService == null) return;
			android.util.Log.i("NuomiCast", "restartMediaRenderer 旧实例: " + (mediaRenderer != null));
			if (mediaRenderer != null) {
				upnpService.getRegistry().removeDevice(mediaRenderer.getDevice());
				mediaRenderer = null;
			}
			if (SettingActivity.getRenderOn(ctx)) {
				mediaRenderer = new ZxtMediaRenderer(1, ctx);
				upnpService.getRegistry().addDevice(mediaRenderer.getDevice());
				String newName = SettingActivity.getRenderName(ctx);
				android.util.Log.i("NuomiCast", "MediaRenderer 已重启，新 friendlyName=" + newName);
				// 重新发起 SSDP 搜索，让名字生效更快
				upnpService.getControlPoint().search();
			}
		} catch (Throwable t) {
			android.util.Log.e("NuomiCast", "restartMediaRenderer failed", t);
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
        // This configuration tuning is custom. You can tune every option, you may tune some of them, 
        // or you can create default configuration by
        //  ImageLoaderConfiguration.createDefault(this);
        // method.
        ImageLoaderConfiguration config = new ImageLoaderConfiguration.Builder(context)
                .threadPriority(Thread.NORM_PRIORITY - 2)
                .denyCacheImageMultipleSizesInMemory()
                .discCacheFileNameGenerator(new Md5FileNameGenerator())
                .tasksProcessingOrder(QueueProcessingType.LIFO)
                .enableLogging() // Not necessary in common
                .build();
        // Initialize ImageLoader with configuration.
        ImageLoader.getInstance().init(config);
    }
}
