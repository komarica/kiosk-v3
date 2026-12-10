package com.kioskpos.masung;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.lvrenyang.io.Pos;
import com.lvrenyang.io.USBPrinting;
import com.msprintsdk.PrintCmd;
import com.msprintsdk.UsbDriver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

/**
 * Unified Official Hardware Printer Bridge v3.0:
 * 1) Official Masung V3.0 SDK (com.msprintsdk.UsbDriver + PrintCmd) -> VID 0x0519 (PID 0x2013 / 0x2015)
 * 2) Official W80 80mm SDK (com.lvrenyang.io.USBPrinting + Pos) -> VID 0x067B:0x2303 (PL2303) & VID 0x0FE6:0x811E & generic USB
 * 3) Direct Android UsbManager Bulk OUT ESC/POS fallback
 * 4) Internal UART / RS232 Serial (/dev/ttyS0..ttyS4, /dev/ttyUSB0, /dev/ttyWK0..1)
 */
public class MasungPrinterBridge {

    private static final String ACTION_USB_PERMISSION = "com.kioskpos.masung.USB_PERMISSION";

    private static final Set<Integer> KNOWN_PRINTER_VIDS = new HashSet<>(Arrays.asList(
            0x0519, // 1305 Official Masung V3.0 (PID 0x2013, 0x2015)
            0x067B, // 1659 Official W80 SDK Prolific PL2303 (PID 0x2303)
            0x0FE6, // 4070 Official W80 SDK ICS USB (PID 0x811E)
            0x0483, // 1155 Masung STM32
            0x28E9, // 10473 Masung GD32
            0x1FC9, // 8137 NXP
            0x0416, // 1046 Winbond
            0x1A86, // 6790 CH340
            0x0403, // 1027 FTDI
            0x04B8, // 1208 Epson
            0x6868  // 26728 Thermal
    ));

    private static final String[] CANDIDATE_SERIAL_PORTS = new String[]{
            "/dev/ttyS1", "/dev/ttyS2", "/dev/ttyS3", "/dev/ttyS4",
            "/dev/ttyS0", "/dev/ttyUSB0", "/dev/ttyWK0", "/dev/ttyWK1"
    };

    private final Context context;
    private final WebView webView;
    private final UsbManager usbManager;
    private final UsbDriver masungV3Driver;
    private final USBPrinting w80UsbPrinting;
    private final Pos w80Pos;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (ACTION_USB_PERMISSION.equals(intent.getAction())) {
                if (webView != null) {
                    webView.post(() -> webView.evaluateJavascript(
                            "if(window.onAndroidUsbPermissionResult)window.onAndroidUsbPermissionResult();",
                            null
                    ));
                }
            }
        }
    };

    public MasungPrinterBridge(Context context, WebView webView) {
        this.context = context;
        this.webView = webView;
        this.usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);

        // Initialize Official Masung V3.0 UsbDriver
        this.masungV3Driver = new UsbDriver(this.usbManager, context);
        this.masungV3Driver.setPermissionIntent(buildPermissionPendingIntent());

        // Initialize Official W80 80mm USBPrinting + Pos
        this.w80UsbPrinting = new USBPrinting();
        this.w80Pos = new Pos();
        this.w80Pos.Set(this.w80UsbPrinting);

        registerUsbReceiver();
    }

    private PendingIntent buildPermissionPendingIntent() {
        int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(context.getPackageName());
        return PendingIntent.getBroadcast(context, 0, intent, flags);
    }

    private void registerUsbReceiver() {
        try {
            IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(usbReceiver, filter);
            }
            receiverRegistered = true;
        } catch (Exception ignored) {
        }
    }

    public void cleanup() {
        try {
            if (w80UsbPrinting.IsOpened()) {
                w80UsbPrinting.Close();
            }
        } catch (Exception ignored) {
        }
        try {
            masungV3Driver.closeUsbDevice();
        } catch (Exception ignored) {
        }
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(usbReceiver);
            } catch (Exception ignored) {
            }
            receiverRegistered = false;
        }
    }

    public void autoRequestUsbPermissionOnStartup() {
        UsbDevice candidate = findBestPrinterDevice();
        if (candidate != null && !usbManager.hasPermission(candidate)) {
            usbManager.requestPermission(candidate, buildPermissionPendingIntent());
        }
    }

    private boolean isMasung0519Device(UsbDevice dev) {
        return dev != null && dev.getVendorId() == 0x0519
                && (dev.getProductId() == 0x2013 || dev.getProductId() == 0x2015);
    }

    private boolean isW80SpecificDevice(UsbDevice dev) {
        if (dev == null) return false;
        int vid = dev.getVendorId();
        int pid = dev.getProductId();
        return (vid == 0x067B && pid == 0x2303) || (vid == 0x0FE6 && pid == 0x811E);
    }

    private boolean isKnownOrClass7Printer(UsbDevice dev) {
        if (dev == null) return false;
        if (dev.getDeviceClass() == UsbConstants.USB_CLASS_PRINTER) return true;
        if (KNOWN_PRINTER_VIDS.contains(dev.getVendorId())) return true;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            if (dev.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_PRINTER) {
                return true;
            }
        }
        return false;
    }

    private UsbDevice findBestPrinterDevice() {
        if (usbManager == null) return null;
        HashMap<String, UsbDevice> list = usbManager.getDeviceList();
        // Priority 1: Official Masung 0x0519 (0x2013 / 0x2015)
        for (UsbDevice d : list.values()) {
            if (isMasung0519Device(d)) return d;
        }
        // Priority 2: Official W80 (0x067B:0x2303 PL2303 or 0x0FE6:0x811E)
        for (UsbDevice d : list.values()) {
            if (isW80SpecificDevice(d)) return d;
        }
        // Priority 3: Known thermal VID or USB Class 7 Printer
        for (UsbDevice d : list.values()) {
            if (isKnownOrClass7Printer(d)) return d;
        }
        // Priority 4: Any non-hub USB device exposing a Bulk OUT endpoint
        for (UsbDevice d : list.values()) {
            if (d.getDeviceClass() == UsbConstants.USB_CLASS_HUB) continue;
            for (int i = 0; i < d.getInterfaceCount(); i++) {
                UsbInterface intf = d.getInterface(i);
                // Skip HID touchscreens / mice / keyboards (Class 3)
                if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_HID) continue;
                for (int e = 0; e < intf.getEndpointCount(); e++) {
                    UsbEndpoint ep = intf.getEndpoint(e);
                    if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                            && ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                        return d;
                    }
                }
            }
        }
        return null;
    }

    @JavascriptInterface
    public String requestUsbPermission() {
        UsbDevice dev = findBestPrinterDevice();
        if (dev == null) {
            return "Nije pronađen USB štampač na ploči. Provjerite serijski port (/dev/ttyS1..4).";
        }
        String hexId = String.format("VID:0x%04X PID:0x%04X", dev.getVendorId(), dev.getProductId());
        if (usbManager.hasPermission(dev)) {
            return "USB dozvola je već aktivna za štampač (" + hexId + ").";
        }
        usbManager.requestPermission(dev, buildPermissionPendingIntent());
        return "Poslat zahtjev za USB dozvolu (" + hexId + ") — potvrdite na ekranu.";
    }

    @JavascriptInterface
    public String getPrinterDiagnostics() {
        JSONObject out = new JSONObject();
        try {
            out.put("masungSdkLoaded", true);
            out.put("masungSdkVersion", PrintCmd.GetSDKinformation());
            out.put("w80SdkLoaded", true);

            JSONArray usbArr = new JSONArray();
            if (usbManager != null) {
                for (UsbDevice d : usbManager.getDeviceList().values()) {
                    JSONObject u = new JSONObject();
                    u.put("name", d.getDeviceName());
                    u.put("vendorId", d.getVendorId());
                    u.put("productId", d.getProductId());
                    u.put("vidPidHex", String.format("0x%04X:0x%04X", d.getVendorId(), d.getProductId()));
                    u.put("deviceClass", d.getDeviceClass());
                    u.put("interfaceClass", d.getInterfaceCount() > 0 ? d.getInterface(0).getInterfaceClass() : -1);
                    u.put("hasPermission", usbManager.hasPermission(d));
                    String matchedDriver = "Ostali USB";
                    if (isMasung0519Device(d)) matchedDriver = "Masung V3.0 SDK (com.msprintsdk)";
                    else if (isW80SpecificDevice(d)) matchedDriver = "W80 SDK (printerlibs PL2303/ICS)";
                    else if (isKnownOrClass7Printer(d)) matchedDriver = "USB ESC/POS Printer";
                    u.put("driverMatch", matchedDriver);
                    usbArr.put(u);
                }
            }
            out.put("usbDevices", usbArr);

            JSONArray serArr = new JSONArray();
            for (String p : CANDIDATE_SERIAL_PORTS) {
                File f = new File(p);
                if (f.exists() && f.canWrite()) {
                    serArr.put(p);
                }
            }
            out.put("serialPorts", serArr);
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    @JavascriptInterface
    public String printEscPosBase64(String base64Data, String mode, String serialPort, int baudRate) {
        try {
            byte[] data = Base64.decode(base64Data, Base64.DEFAULT);
            String m = mode == null ? "AUTO" : mode.toUpperCase();
            UsbDevice dev = findBestPrinterDevice();

            // Check USB permission upfront if a USB printer is present and mode uses USB
            if (dev != null && !"ANDROID_SERIAL".equals(m) && !usbManager.hasPermission(dev)) {
                usbManager.requestPermission(dev, buildPermissionPendingIntent());
                return jsonResult(false, "USB Permission", "Potvrdite dozvolu za USB štampač na ekranu i kliknite ponovo");
            }

            // TIER 1: Official Masung V3.0 SDK (com.msprintsdk.UsbDriver) for VID 0x0519 (PID 0x2013 / 0x2015)
            if ("MASUNG_V3_SDK".equals(m) || (("AUTO".equals(m) || "ANDROID_SDK".equals(m)) && isMasung0519Device(dev))) {
                String err = tryPrintMasungV3(dev, data);
                if (err == null) {
                    return jsonResult(true, "Masung V3.0 SDK (com.msprintsdk)", "Listić odštampan");
                }
                if ("MASUNG_V3_SDK".equals(m)) {
                    return jsonResult(false, "Masung V3.0 SDK", err);
                }
            }

            // TIER 2: Official W80 80mm SDK (com.lvrenyang.io.USBPrinting)
            // Essential for PL2303 (0x067B:0x2303) & 0x0FE6:0x811E, and also works cleanly on standard USB printers
            if ("W80_SDK".equals(m) || (("AUTO".equals(m) || "ANDROID_SDK".equals(m)) && dev != null)) {
                String err = tryPrintW80Sdk(dev, data);
                if (err == null) {
                    return jsonResult(true, "W80 Official SDK (USBPrinting)", "Listić odštampan");
                }
                if ("W80_SDK".equals(m)) {
                    return jsonResult(false, "W80 SDK", err);
                }
            }

            // TIER 3: Direct Android UsbManager Bulk OUT ESC/POS
            if (("AUTO".equals(m) || "ANDROID_USB".equals(m) || "ANDROID_SDK".equals(m)) && dev != null) {
                String err = tryPrintNativeUsb(dev, data);
                if (err == null) {
                    return jsonResult(true, "Android Direct USB ESC/POS", "Listić odštampan");
                }
                if ("ANDROID_USB".equals(m)) {
                    return jsonResult(false, "Android USB", err);
                }
            }

            // TIER 4: Internal UART / RS232 Serial (/dev/ttyS0..4)
            if ("AUTO".equals(m) || "ANDROID_SERIAL".equals(m)) {
                String serErr = tryPrintViaSerial(data, serialPort, baudRate);
                if (serErr == null) {
                    return jsonResult(true, "Masung Serijski Port", "Odštampano na " + serialPort);
                }
                return jsonResult(false, "USB / Serial", serErr);
            }

            return jsonResult(false, m, "Štampač nije detektovan");
        } catch (Exception e) {
            return jsonResult(false, "Exception", e.getMessage());
        }
    }

    private synchronized String tryPrintMasungV3(UsbDevice dev, byte[] data) {
        if (dev == null) return "Nema USB uređaja";
        if (!isMasung0519Device(dev)) {
            return "Uređaj nije VID 0x0519 (PID 0x2013/0x2015) za com.msprintsdk.UsbDriver";
        }
        try {
            masungV3Driver.usbAttached(dev);
            if (!masungV3Driver.openUsbDevice(dev)) {
                return "Masung UsbDriver.openUsbDevice nije uspio";
            }
            try {
                masungV3Driver.write(PrintCmd.SetClean(), dev);
                int written = masungV3Driver.write(data, data.length, dev);
                if (written < 0) {
                    return "Masung UsbDriver.write vratio grešku (" + written + ")";
                }
                return null;
            } finally {
                masungV3Driver.closeUsbDevice(dev);
            }
        } catch (Exception e) {
            return "Masung V3.0 izuzetak: " + e.getMessage();
        }
    }

    private synchronized String tryPrintW80Sdk(UsbDevice dev, byte[] data) {
        if (dev == null) return "Nema USB uređaja za W80 SDK";
        try {
            if (!w80UsbPrinting.Open(usbManager, dev)) {
                return "W80 USBPrinting.Open nije uspio";
            }
            try {
                int written = w80Pos.IO.Write(data, 0, data.length);
                if (written != data.length) {
                    return "W80 Write poslao " + written + "/" + data.length + " bajtova";
                }
                return null;
            } finally {
                w80UsbPrinting.Close();
            }
        } catch (Exception e) {
            try { w80UsbPrinting.Close(); } catch (Exception ignored) {}
            return "W80 SDK izuzetak: " + e.getMessage();
        }
    }

    private synchronized String tryPrintNativeUsb(UsbDevice dev, byte[] data) {
        UsbInterface targetInterface = null;
        UsbEndpoint targetEndpoint = null;

        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface intf = dev.getInterface(i);
            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_HID) continue;
            for (int e = 0; e < intf.getEndpointCount(); e++) {
                UsbEndpoint ep = intf.getEndpoint(e);
                if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                        && ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                    targetInterface = intf;
                    targetEndpoint = ep;
                    if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_PRINTER) {
                        break;
                    }
                }
            }
            if (targetEndpoint != null && targetInterface.getInterfaceClass() == UsbConstants.USB_CLASS_PRINTER) {
                break;
            }
        }

        if (targetInterface == null || targetEndpoint == null) {
            return "USB uređaj nema Bulk OUT endpoint";
        }

        UsbDeviceConnection conn = usbManager.openDevice(dev);
        if (conn == null) return "Ne mogu da otvorim USB konekciju";

        try {
            if (!conn.claimInterface(targetInterface, true)) {
                return "Ne mogu da preuzmem USB interfejs";
            }
            int offset = 0;
            int chunkSize = 4096;
            while (offset < data.length) {
                int len = Math.min(chunkSize, data.length - offset);
                byte[] chunk = Arrays.copyOfRange(data, offset, offset + len);
                int transferred = conn.bulkTransfer(targetEndpoint, chunk, len, 4000);
                if (transferred < 0) {
                    return "USB bulkTransfer greška (" + transferred + ")";
                }
                offset += len;
            }
            return null;
        } finally {
            try { conn.releaseInterface(targetInterface); } catch (Exception ignored) {}
            conn.close();
        }
    }

    private String tryPrintViaSerial(byte[] data, String preferredPort, int baudRate) {
        String portToUse = null;
        if (preferredPort != null && new File(preferredPort).canWrite()) {
            portToUse = preferredPort;
        } else {
            for (String candidate : CANDIDATE_SERIAL_PORTS) {
                File f = new File(candidate);
                if (f.exists() && f.canWrite()) {
                    portToUse = candidate;
                    break;
                }
            }
        }
        if (portToUse == null) {
            return "Nijedan USB niti serijski (/dev/ttyS*) štampač nije dostupan";
        }
        int baud = baudRate > 0 ? baudRate : 115200;
        try {
            Runtime.getRuntime().exec(new String[]{
                    "sh", "-c",
                    "stty -F " + portToUse + " " + baud + " cs8 -parenb -cstopb raw -echo"
            }).waitFor();
        } catch (Exception ignored) {
        }
        try (FileOutputStream fos = new FileOutputStream(new File(portToUse))) {
            fos.write(data);
            fos.flush();
            return null;
        } catch (Exception e) {
            return "Serijski port (" + portToUse + ") greška: " + e.getMessage();
        }
    }

    private String jsonResult(boolean ok, String method, String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("method", method);
            o.put("message", message);
            return o.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"message\":\"JSON error\"}";
        }
    }
}
