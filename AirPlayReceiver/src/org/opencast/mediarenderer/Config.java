package org.opencast.mediarenderer;

import org.opencast.media.airplay.BuildInfo;

public final class Config {
    static final String VERSION = BuildInfo.VERSION;
    public static final String APP_NAME = "OpenCast";
    public static final String FRIENDLY_NAME = BuildInfo.NAME + " (OpenCast)";
    /** Built for a TV instead of the projector (see build.sh). */
    public static final boolean TV = BuildInfo.TV;
    /** What on-screen texts call this device. */
    public static final String DEVICE = TV ? "TV" : "projector";
    public static final int HTTP_PORT = 8090;
    static final String SMARTTUBE_PACKAGE = "org.smarttube.stable";
    /** Uploaded files kept on disk (newest first). */
    static final int KEEP_UPLOADS = 3;
    /** Free space that an upload must leave untouched. */
    static final long UPLOAD_RESERVE_BYTES = 200L * 1024 * 1024;

    private Config() {
    }
}
