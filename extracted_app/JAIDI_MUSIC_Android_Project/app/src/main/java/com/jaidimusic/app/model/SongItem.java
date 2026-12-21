package com.jaidimusic.app.model;

import org.json.JSONObject;

public class SongItem {
    public String filePath;
    public String contentUri;
    public String title;
    public String artist;
    public String album;
    public String folder;
    public long durationMs;
    public long dateAddedSec;
    public int playCount;
    public long lastModified;
    public long fileSize;

    public SongItem() {}

    public SongItem(
            String filePath,
            String contentUri,
            String title,
            String artist,
            String album,
            String folder,
            long durationMs,
            long dateAddedSec,
            int playCount,
            long lastModified
    ) {
        this(filePath, contentUri, title, artist, album, folder, durationMs, dateAddedSec, playCount, lastModified, 0L);
    }

    public SongItem(
            String filePath,
            String contentUri,
            String title,
            String artist,
            String album,
            String folder,
            long durationMs,
            long dateAddedSec,
            int playCount,
            long lastModified,
            long fileSize
    ) {
        this.filePath = filePath;
        this.contentUri = contentUri;
        this.title = title;
        this.artist = artist;
        this.album = album;
        this.folder = folder;
        this.durationMs = durationMs;
        this.dateAddedSec = dateAddedSec;
        this.playCount = playCount;
        this.lastModified = lastModified;
        this.fileSize = Math.max(0L, fileSize);
    }

    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("filePath", filePath != null ? filePath : "");
            obj.put("title", title != null ? title : "Unknown Title");
            obj.put("artist", artist != null ? artist : "Unknown Artist");
            obj.put("album", album != null ? album : "Unknown Album");
            obj.put("folder", folder != null ? folder : "Music");
            obj.put("durationMs", durationMs);
            obj.put("dateAddedSec", dateAddedSec);
            obj.put("playCount", playCount);
            obj.put("lastModified", lastModified);
            obj.put("fileSize", fileSize);
            // WebView lazily requests /jaidi-art?path=...; 404 renders default placeholder cleanly
            obj.put("hasArt", true);
        } catch (Exception ignored) {}
        return obj;
    }

    public static SongItem fromJson(JSONObject obj) {
        if (obj == null) return null;
        String fp = obj.optString("filePath", "");
        if (fp.isEmpty()) return null;
        return new SongItem(
                fp,
                obj.optString("contentUri", ""),
                obj.optString("title", "Unknown Title"),
                obj.optString("artist", "Unknown Artist"),
                obj.optString("album", "Unknown Album"),
                obj.optString("folder", "Music"),
                obj.optLong("durationMs", 0L),
                obj.optLong("dateAddedSec", 0L),
                obj.optInt("playCount", 0),
                obj.optLong("lastModified", 1L),
                obj.optLong("fileSize", 0L)
        );
    }
}
