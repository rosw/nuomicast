package com.zxt.dlna.activity;

import android.app.TabActivity;
import android.content.Intent;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.RadioGroup.OnCheckedChangeListener;
import android.widget.TabHost;
import com.zxt.dlna.R;

@SuppressWarnings("deprecation")
public class IndexActivity extends TabActivity {

	public static TabHost mTabHost;

	private static RadioButton mDeviceRb;
	private static RadioButton mSettingsRb;

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		setContentView(R.layout.index);
		findViews();
	}

	private void findViews() {

		mDeviceRb = (RadioButton) findViewById(R.id.main_tab_devices);
		mSettingsRb = (RadioButton) findViewById(R.id.main_tab_settings);

		mTabHost = this.getTabHost();

		TabHost.TabSpec spec;
		Intent intent;

		intent = new Intent().setClass(this, DevicesActivity.class);
		spec = mTabHost.newTabSpec(getString(R.string.device))
				.setIndicator(getString(R.string.device)).setContent(intent);
		mTabHost.addTab(spec);

		intent = new Intent().setClass(this, SettingActivity.class);
		spec = mTabHost.newTabSpec(getString(R.string.setting))
				.setIndicator(getString(R.string.setting)).setContent(intent);
		mTabHost.addTab(spec);
		mTabHost.setCurrentTab(0);

		RadioGroup radioGroup = (RadioGroup) this
				.findViewById(R.id.main_tab_group);
		radioGroup.setOnCheckedChangeListener(new OnCheckedChangeListener() {

			@Override
			public void onCheckedChanged(RadioGroup group, int checkedId) {
				switch (checkedId) {
				case R.id.main_tab_devices:
					mTabHost.setCurrentTab(0);
					break;
				case R.id.main_tab_settings:
					mTabHost.setCurrentTab(1);
					break;
				default:
					break;
				}
			}
		});
	}

	@Override
	public boolean onCreateOptionsMenu(Menu menu) {
		menu.add(0, 0, 0, R.string.menu_exit).setIcon(
				android.R.drawable.ic_menu_close_clear_cancel);
		return true;
	}

	@Override
	public boolean onOptionsItemSelected(MenuItem item) {
		switch (item.getItemId()) {
		case 0:
			finish();
			System.exit(0);
			break;
		}
		return false;
	}

	/**
	 * @deprecated ContentActivity 旧调用 —— Control Tab 已删除，变成空操作
	 */
	@Deprecated
	public static void setSelect() {
		// no-op: Control Tab removed, nothing to select
	}

	/**
	 * 焦点链：子页面 ↔ TabBar
	 * - KEYCODE_DPAD_DOWN 从子页面把焦点传给当前选中的 Tab
	 * - KEYCODE_DPAD_UP 从 TabBar 把焦点传给子页面第一个可聚焦元素
	 * - KEYCODE_DPAD_LEFT/RIGHT 在 TabBar 内部切换 Tab
	 * - KEYCODE_ENTER 焦点在 TabBar 时触发选中
	 */
	@Override
	public boolean dispatchKeyEvent(KeyEvent event) {
		if (event.getAction() == KeyEvent.ACTION_DOWN) {
			View currentFocus = getCurrentFocus();
			int keyCode = event.getKeyCode();

			boolean focusOnTabBar = currentFocus != null && (
					currentFocus.getId() == R.id.main_tab_devices
					|| currentFocus.getId() == R.id.main_tab_settings);

			if (focusOnTabBar) {
				if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
					currentFocus.performClick();
					return true;
				}
				if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
					View firstInChild = findFocusableViewInChildren();
					if (firstInChild != null) {
						firstInChild.requestFocus();
						return true;
					}
				}
				if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
					boolean right = keyCode == KeyEvent.KEYCODE_DPAD_RIGHT;
					RadioButton next = currentFocus == mDeviceRb
							? (right ? mSettingsRb : mSettingsRb)
							: (right ? mDeviceRb : mDeviceRb);
					next.requestFocus();
					next.setChecked(true);
					mTabHost.setCurrentTab(next == mDeviceRb ? 0 : 1);
					return true;
				}
			} else {
				if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
					RadioButton active = (mDeviceRb != null && mDeviceRb.isChecked())
							? mDeviceRb : mSettingsRb;
					if (active != null) {
						active.requestFocus();
						return true;
					}
				}
			}
		}
		return super.dispatchKeyEvent(event);
	}

	// 找到 Tab content 里（子 Activity）的第一个可聚焦 View
	private View findFocusableViewInChildren() {
		if (mTabHost == null) return null;
		View tabContent = mTabHost.findViewById(android.R.id.tabcontent);
		if (tabContent == null) return null;
		return findFirstFocusable(tabContent);
	}

	private View findFirstFocusable(View v) {
		if (v.isFocusable() && v.getVisibility() == View.VISIBLE) return v;
		if (v instanceof android.view.ViewGroup) {
			android.view.ViewGroup g = (android.view.ViewGroup) v;
			for (int i = 0; i < g.getChildCount(); i++) {
				View r = findFirstFocusable(g.getChildAt(i));
				if (r != null) return r;
			}
		}
		return null;
	}
}
