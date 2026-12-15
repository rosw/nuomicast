/*
 * MIT License
 *
 * Copyright (c) 2019 dsafa22, All Rights Reserved.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.zxt.dlna.dmp.airplay;

import java.net.NetworkInterface;
import java.util.Collections;
import java.util.List;

public class NetUtils {

    public static String getLocalMacAddress() {
        try {
            List<NetworkInterface> all = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface nif : all) {
                if (!nif.getName().equalsIgnoreCase("wlan0")) continue;

                byte[] macBytes = nif.getHardwareAddress();
                if (macBytes == null) {
                    return "";
                }

                StringBuilder res1 = new StringBuilder();
                for (byte b : macBytes) {
                    res1.append(String.format("%02X:", b));
                }

                if (res1.length() > 0) {
                    res1.deleteCharAt(res1.length() - 1);
                }
                return res1.toString();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return "00:00:00:00:00:00";
    }

    public static byte[] getLocalMacAddress2() {
        try {
            // ★ 以当前承载业务的 IP 所在网卡为准：
            //   无线关闭但 wlan0 接口仍存在时，若优先取 wlan0 会拿到没在用的 MAC，
            //   导致 iOS 上设备标识反复变化、出现重复记录。
            String ip = com.zxt.dlna.application.BaseApplication.getHostAddress();
            if (ip != null && ip.length() > 0) {
                NetworkInterface byIp = NetworkInterface.getByInetAddress(
                        java.net.InetAddress.getByName(ip));
                if (byIp != null) {
                    byte[] macBytes = byIp.getHardwareAddress();
                    if (macBytes != null && macBytes.length > 0) {
                        return macBytes;
                    }
                }
            }

            List<NetworkInterface> all = Collections.list(NetworkInterface.getNetworkInterfaces());
            // 兜底顺序：wlan0 → eth0 → 任意非回环网卡
            NetworkInterface chosen = null;
            for (NetworkInterface nif : all) {
                if (nif.getName().equalsIgnoreCase("wlan0")) {
                    chosen = nif;
                    break;
                }
            }
            if (chosen == null) {
                for (NetworkInterface nif : all) {
                    if (nif.getName().equalsIgnoreCase("eth0")) {
                        chosen = nif;
                        break;
                    }
                }
            }
            if (chosen == null) {
                for (NetworkInterface nif : all) {
                    if (!nif.isLoopback() && nif.getHardwareAddress() != null) {
                        chosen = nif;
                        break;
                    }
                }
            }
            if (chosen != null) {
                byte[] macBytes = chosen.getHardwareAddress();
                if (macBytes != null && macBytes.length > 0) {
                    return macBytes;
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return new byte[]{0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
    }

    /** byte[] → colon-separated MAC string (debug 用) */
    public static String bytesToHex(byte[] bytes) {
        if (bytes == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < bytes.length; i++) {
            sb.append(String.format("%02X", bytes[i]));
            if (i < bytes.length - 1) sb.append(":");
        }
        return sb.toString();
    }

}
