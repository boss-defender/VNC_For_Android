package com.vncguard.agent;

/** Wire constants shared by the Android agent and vnc_controll.py. */
public final class Wire {
    public static final int PROTO = 1;
    public static final int T_JSON = 1;
    public static final int T_SCREEN = 2;
    public static final int T_FILE_UP = 3;
    public static final int T_FILE_DOWN = 4;
    public static final int T_PING = 5;
    public static final int T_PONG = 6;
    public static final int T_ENC = 7;
    /** Live microphone PCM: [rate:2][channels:1][bits:1][pcm...] (agent -> controller). */
    public static final int T_AUDIO = 8;
    public static final int MAX_FRAME = 16 * 1024 * 1024;
    public static final int WS_PATH = 0;
    public static final String WS_URI = "/agent";
    public static final String WS_PROTOCOL = "vncguard.v1";
    public static final String SESSION_INFO = "vncguard-session-v1";
    public static final String USER_AGENT = "VNCGuard-Android/1.0";

    public static final class Msg {
        public final int type;
        public final byte[] data;
        public Msg(int type, byte[] data) {
            this.type = type;
            this.data = data == null ? new byte[0] : data;
        }
    }

    private Wire() {}
}
