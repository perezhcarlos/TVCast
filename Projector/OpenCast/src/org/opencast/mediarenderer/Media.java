package org.opencast.mediarenderer;

import android.net.Uri;

import java.util.Locale;

/** Guessing what a URL or file is from its MIME type and name. */
final class Media {
    private Media() {
    }

    private static final String VIDEO_EXT = " mp4 m4v mkv webm mov avi ts m2ts mts mpg mpeg flv wmv 3gp m3u8 ";
    private static final String AUDIO_EXT = " mp3 m4a aac flac wav ogg oga opus wma mka amr ";
    private static final String IMAGE_EXT = " jpg jpeg png gif bmp webp heic heif ";

    static String extension(String uri) {
        String path = uri;
        try {
            String p = Uri.parse(uri).getPath();
            if (p != null) path = p;
        } catch (RuntimeException ignored) {
        }
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash || dot == path.length() - 1) return "";
        String ext = path.substring(dot + 1).toLowerCase(Locale.US);
        return ext.length() > 5 ? "" : ext;
    }

    static String nameOf(String uri) {
        String path = uri;
        try {
            String p = Uri.parse(uri).getLastPathSegment();
            if (p != null) path = p;
        } catch (RuntimeException ignored) {
        }
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /** "video", "audio", "image" or "" when neither the MIME type nor the name tells. */
    static String kindFor(String mime, String uri) {
        String m = mime == null ? "" : mime.toLowerCase(Locale.US);
        if (m.startsWith("image/")) return "image";
        if (m.startsWith("audio/")) return "audio";
        if (m.startsWith("video/") || m.equals("application/x-mpegurl") || m.equals("application/vnd.apple.mpegurl")) {
            return "video";
        }
        String ext = " " + extension(uri == null ? "" : uri) + " ";
        if (ext.length() > 2) {
            if (IMAGE_EXT.contains(ext)) return "image";
            if (AUDIO_EXT.contains(ext)) return "audio";
            if (VIDEO_EXT.contains(ext)) return "video";
        }
        return "";
    }

    static boolean isYouTube(String url) {
        try {
            Uri u = Uri.parse(url);
            String host = u.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.US);
            return host.equals("youtu.be") || host.equals("youtube.com") || host.endsWith(".youtube.com");
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * SmartTube's intent filter only lists youtube.com, www.youtube.com, m.youtube.com
     * and youtu.be, so other hosts (music.youtube.com) are rewritten to www.
     */
    static String youTubeForSmartTube(String url) {
        Uri u = Uri.parse(url);
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
        if (host.equals("youtu.be") || host.equals("youtube.com") || host.equals("www.youtube.com")
                || host.equals("m.youtube.com")) {
            return url;
        }
        return u.buildUpon().scheme("https").authority("www.youtube.com").build().toString();
    }
}
