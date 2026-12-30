package org.opencast.mediarenderer;

final class Config {
    static final String VERSION = "1.3";
    static final String APP_NAME = "OpenCast";
    static final String FRIENDLY_NAME = BuildInfo.NAME + " (OpenCast)";
    /** Built for a TV instead of the projector (see build.sh). */
    static final boolean TV = BuildInfo.TV;
    /** What on-screen texts call this device. */
    static final String DEVICE = TV ? "TV" : "projector";
    static final int HTTP_PORT = 8090;
    static final String SMARTTUBE_PACKAGE = "org.smarttube.stable";
    /** Uploaded files kept on disk (newest first). */
    static final int KEEP_UPLOADS = 3;
    /** Free space that an upload must leave untouched. */
    static final long UPLOAD_RESERVE_BYTES = 200L * 1024 * 1024;

    private Config() {
    }
}
