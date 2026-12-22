package com.cb08.recordcard;

import android.bluetooth.BluetoothDevice;

/** 扫描到的 BLE 设备 */
public class DeviceInfo {
    public BluetoothDevice device;
    public String name;
    public String address;
    public int rssi = -127;
    /** 广播中是否包含 AE20 服务 */
    public boolean hasService;

    public DeviceInfo(BluetoothDevice device, String name, int rssi, boolean hasService) {
        this.device = device;
        this.name = name;
        this.address = addrOf(device);
        this.rssi = rssi;
        this.hasService = hasService;
    }

    /**
     * 安全读取设备地址。Android 12+ 撤销 BLUETOOTH_CONNECT 后 getAddress() 会抛
     * SecurityException，在扫描回调里抛出会直接崩进程，因此统一兜底（M-04）。
     */
    public static String addrOf(BluetoothDevice d) {
        if (d == null) {
            return "??";
        }
        try {
            String a = d.getAddress();
            return a == null || a.length() == 0 ? "??" : a;
        } catch (SecurityException e) {
            return "??";
        } catch (Exception e) {
            return "??";
        }
    }

    public String displayName() {
        if (name != null && name.length() > 0) {
            return name;
        }
        return hasService ? "CB08 录音笔" : "未知设备";
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof DeviceInfo)) {
            return false;
        }
        return address != null && address.equals(((DeviceInfo) o).address);
    }

    @Override
    public int hashCode() {
        return address == null ? 0 : address.hashCode();
    }
}
