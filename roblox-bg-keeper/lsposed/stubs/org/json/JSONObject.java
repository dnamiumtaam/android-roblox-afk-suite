package org.json;

public class JSONObject {
    public JSONObject() {}
    public JSONObject(String json) throws JSONException {}
    public boolean optBoolean(String name, boolean fallback) { return fallback; }
    public int optInt(String name, int fallback) { return fallback; }
    public long optLong(String name, long fallback) { return fallback; }
    public String optString(String name, String fallback) { return fallback; }
    public String optString(String name) { return ""; }
    public JSONObject optJSONObject(String name) { return null; }
    public JSONArray optJSONArray(String name) { return null; }
    public JSONObject put(String name, boolean value) throws JSONException { return this; }
    public JSONObject put(String name, int value) throws JSONException { return this; }
    public JSONObject put(String name, long value) throws JSONException { return this; }
    public JSONObject put(String name, Object value) throws JSONException { return this; }
    @Override public String toString() { return "{}"; }
}
