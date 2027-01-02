package org.opencast.mediarenderer;

import org.json.JSONObject;

final class Json {
    private Json() {
    }

    static String ok() {
        return "{\"ok\":true}";
    }

    static String error(String message) {
        try {
            return new JSONObject().put("ok", false).put("error", message == null ? "error" : message).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"error\"}";
        }
    }
}
