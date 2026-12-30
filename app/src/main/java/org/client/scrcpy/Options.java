package org.client.scrcpy;

import android.text.TextUtils;

public class Options {

    public static final String CODEC_H264 = "h264";
    public static final String CODEC_H265 = "h265";
    public static final String DEFAULT_ENCODER = "-";

    private String ip;
    private int maxSize;
    private int bitRate;
    private boolean tunnelForward;
    private boolean enableAudioForward = true;
    private String videoCodec = CODEC_H264;
    private String videoEncoder = DEFAULT_ENCODER;
    private int frameRate = 60;
    // 被控手机上 server 监听的端口；每个应用窗口各用一个不同的端口
    private int devicePort = 7007;
    // 为 true 时在被控手机上新建一块虚拟屏幕，应用开在虚拟屏幕上（不占用手机本身的屏幕）
    private boolean virtualDisplay = false;
    // 虚拟屏幕模式下要启动的应用包名
    private String startApp = "";

    // 监控模式：非 null 时镜像摄像头而不是屏幕，取值 "back" / "front"
    private String cameraFacing = null;
    // 被控手机不支持摄像头模式、退回屏幕镜像时，声音开关用这个值
    private boolean fallbackAudio = false;

    public String getCameraFacing() {
        return cameraFacing;
    }

    /** 开启摄像头模式；mic 表示是否传麦克风声音。 */
    public void useCamera(String facing) {
        fallbackAudio = enableAudioForward;
        cameraFacing = facing;
        enableAudioForward = true; // 麦克风总是采集：录像要带声音，是否播放由界面决定
    }

    /** 退回屏幕镜像。 */
    public void cancelCamera() {
        cameraFacing = null;
        enableAudioForward = fallbackAudio;
    }

    public int getDevicePort() {
        return devicePort;
    }

    public void setDevicePort(int devicePort) {
        this.devicePort = devicePort;
    }

    public boolean isVirtualDisplay() {
        return virtualDisplay;
    }

    public void setVirtualDisplay(boolean virtualDisplay) {
        this.virtualDisplay = virtualDisplay;
    }

    public String getStartApp() {
        return startApp;
    }

    public void setStartApp(String startApp) {
        this.startApp = startApp == null ? "" : startApp.trim();
    }

    public String getIp() {
        return ip;
    }

    public void setIp(String ip) {
        this.ip = ip;
    }

    public boolean isEnableAudioForward() {
        return enableAudioForward;
    }

    public void setEnableAudioForward(boolean enableAudioForward) {
        this.enableAudioForward = enableAudioForward;
    }

    public int getMaxSize() {
        return maxSize;
    }

    public void setMaxSize(int maxSize) {
        this.maxSize = maxSize;
    }

    public int getBitRate() {
        return bitRate;
    }

    public void setBitRate(int bitRate) {
        this.bitRate = bitRate;
    }

    public boolean isTunnelForward() {
        return tunnelForward;
    }

    public void setTunnelForward(boolean tunnelForward) {
        this.tunnelForward = tunnelForward;
    }

    public String getVideoCodec() {
        return videoCodec;
    }

    public void setVideoCodec(String videoCodec) {
        this.videoCodec = normalizeCodec(videoCodec);
    }

    public String getVideoEncoder() {
        return videoEncoder;
    }

    public void setVideoEncoder(String videoEncoder) {
        if (TextUtils.isEmpty(videoEncoder) || DEFAULT_ENCODER.equals(videoEncoder)) {
            this.videoEncoder = DEFAULT_ENCODER;
        } else {
            this.videoEncoder = videoEncoder.trim();
        }
    }

    public int getFrameRate() {
        return frameRate;
    }

    public void setFrameRate(int frameRate) {
        this.frameRate = frameRate > 0 ? frameRate : 60;
    }

    public String getVideoMimeType() {
        return mimeForCodec(videoCodec);
    }

    public boolean hasCustomEncoder() {
        return !TextUtils.isEmpty(videoEncoder) && !DEFAULT_ENCODER.equals(videoEncoder);
    }

    public static String normalizeCodec(String codec) {
        if (codec == null) {
            return CODEC_H264;
        }
        String value = codec.trim().toLowerCase();
        if ("h265".equals(value) || "hevc".equals(value)) {
            return CODEC_H265;
        }
        return CODEC_H264;
    }

    public static String mimeForCodec(String codec) {
        return CODEC_H265.equals(normalizeCodec(codec)) ? "video/hevc" : "video/avc";
    }

    /**
     * Restore options from server args. Extra args are optional for backward compatibility.
     */
    public static Options createOptions(String[] args) {
        Options options = new Options();
        options.ip = args[0];
        options.maxSize = Integer.parseInt(args[1]) & ~7;
        options.bitRate = Integer.parseInt(args[2]);
        options.tunnelForward = Boolean.parseBoolean(args[3]);
        options.enableAudioForward = Boolean.parseBoolean(args[4]);
        if (args.length > 5) {
            options.setVideoCodec(args[5]);
        }
        if (args.length > 6) {
            options.setVideoEncoder(args[6]);
        }
        if (args.length > 7) {
            options.setFrameRate(Integer.parseInt(args[7]));
        }
        if (args.length > 8) {
            options.devicePort = Integer.parseInt(args[8]);
        }
        if (args.length > 9) {
            options.virtualDisplay = "vd".equals(args[9]);
        }
        if (args.length > 10 && !"-".equals(args[10])) {
            options.setStartApp(args[10]);
        }
        return options;
    }

    /**
     * Serialize options as args for the scrcpy server process.
     */
    public String[] optionsToArgs() {
        return new String[]{
                ip,
                Long.toString(maxSize),
                Long.toString(bitRate),
                String.valueOf(tunnelForward),
                String.valueOf(enableAudioForward),
                videoCodec,
                hasCustomEncoder() ? videoEncoder : DEFAULT_ENCODER,
                Integer.toString(frameRate),
                Integer.toString(devicePort),
                virtualDisplay ? "vd" : "-",
                startApp.isEmpty() ? "-" : startApp
        };
    }
}
