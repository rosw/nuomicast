package com.zxt.dlna.activity;

import com.zxt.dlna.application.BaseApplication;
import com.zxt.dlna.util.PreferenceHead;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.preference.Preference;
import android.preference.PreferenceActivity;
import android.preference.PreferenceCategory;
import android.preference.PreferenceManager;
import android.preference.PreferenceScreen;
import android.view.KeyEvent;
import android.view.Window;
import com.zxt.dlna.R;

public class SettingActivity extends PreferenceActivity {

	private SharedPreferences.OnSharedPreferenceChangeListener mPrefListener;

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		addPreferencesFromResource(R.xml.preference);
		addTitleBar();

		// ★ 监听设置变化
		// player_name 改名 → 重启 MediaRenderer + AirPlay（设备名统一，必须一起改）
		// dmr_status     → 只重启 MediaRenderer
		// airplay_status → 单独控制 AirPlay Service 启停
		mPrefListener = new SharedPreferences.OnSharedPreferenceChangeListener() {
			@Override
			public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
				if ("player_name".equals(key)) {
					android.util.Log.i("NuomiCast", "设置变更: player_name → 重启 MediaRenderer + AirPlay");
					BaseApplication.restartMediaRenderer(SettingActivity.this);
					if (sp.getBoolean("airplay_status", false)) {
						com.zxt.dlna.dmp.AirPlayService.restart(SettingActivity.this);
					}
				} else if ("dmr_status".equals(key)) {
					android.util.Log.i("NuomiCast", "设置变更: dmr_status → 重启 MediaRenderer");
					BaseApplication.restartMediaRenderer(SettingActivity.this);
				} else if ("airplay_status".equals(key)) {
					boolean on = sp.getBoolean("airplay_status", false);
					android.util.Log.i("NuomiCast", "设置变更: airplay_status → " + on);
					Intent intent = new Intent(SettingActivity.this, com.zxt.dlna.dmp.AirPlayService.class);
					intent.setAction(on
							? com.zxt.dlna.dmp.AirPlayService.ACTION_START
							: com.zxt.dlna.dmp.AirPlayService.ACTION_STOP);
					SettingActivity.this.startService(intent);
				}
			}
		};
		PreferenceManager.getDefaultSharedPreferences(this).registerOnSharedPreferenceChangeListener(mPrefListener);
	}

	@Override
	protected void onDestroy() {
		super.onDestroy();
		if (mPrefListener != null) {
			PreferenceManager.getDefaultSharedPreferences(this).unregisterOnSharedPreferenceChangeListener(mPrefListener);
		}
	}

	@Override
	public boolean onPreferenceTreeClick(PreferenceScreen preferenceScreen,
			Preference preference) {
		if (preference.getKey().equals("about")) {
			Intent intent = new Intent(SettingActivity.this,
					AboutActivity.class);
			startActivity(intent);
		}
		return super.onPreferenceTreeClick(preferenceScreen, preference);
	}

	public static boolean getRenderOn(Context context) {
		SharedPreferences prefs = PreferenceManager
				.getDefaultSharedPreferences(context);
		return prefs.getBoolean("dmr_status", true);
	}

	public static boolean getAirPlayOn(Context context) {
		SharedPreferences prefs = PreferenceManager
				.getDefaultSharedPreferences(context);
		return prefs.getBoolean("airplay_status", false);
	}

	public static String getRenderName(Context context) {
		SharedPreferences prefs = PreferenceManager
				.getDefaultSharedPreferences(context);
		return prefs.getString("player_name",
				context.getString(R.string.player_name_local));
	}

	public static boolean getDmsOn(Context context) {
		SharedPreferences prefs = PreferenceManager
				.getDefaultSharedPreferences(context);
		return prefs.getBoolean("dms_status", true);
	}

	public static String getDeviceName(Context context) {
		SharedPreferences prefs = PreferenceManager
				.getDefaultSharedPreferences(context);
		return prefs.getString("dms_name",
				context.getString(R.string.device_local));
	}

	public static int getSlideTime(Context context) {
		SharedPreferences prefs = PreferenceManager
				.getDefaultSharedPreferences(context);
		return Integer.valueOf(prefs.getString("image_slide_time", "5"));
	}

	private void addTitleBar() {
		PreferenceScreen preferenceScreen = getPreferenceScreen();
		PreferenceHead ph = new PreferenceHead(this);
		ph.setOrder(0);
		preferenceScreen.addPreference(ph);
	}

	@Override
	public boolean onKeyDown(int keyCode, KeyEvent event) {
		if (keyCode == KeyEvent.KEYCODE_BACK) {
			return true;
		}
		return super.onKeyDown(keyCode, event);
	}
}
