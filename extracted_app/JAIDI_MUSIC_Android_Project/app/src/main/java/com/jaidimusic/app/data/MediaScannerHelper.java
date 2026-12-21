package com.jaidimusic.app.data;

import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.MediaStore;

import com.jaidimusic.app.model.SongItem;

import org.json.JSONArray;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MediaScannerHelper {
    public static final String PREFS_NAME = "jaidi_music_prefs";
    private static final String KEY_CACHED_SONGS = "cached_songs_json_v4";
    private static final String KEY_PLAY_PREFIX = "play_count_";

    // Fast path -> contentUri lookup for Scoped Storage / SD cards
    private static final Map<String, String> PATH_TO_URI = new ConcurrentHashMap<>();

    public static String lookupContentUri(String filePath) {
        if (filePath == null) return null;
        return PATH_TO_URI.get(filePath);
    }

    public static void rememberUri(String filePath, String uriString) {
        if (filePath != null && uriString != null && !uriString.isEmpty()) {
            PATH_TO_URI.put(filePath, uriString);
        }
    }

    public static int getPlayCount(Context context, String filePath) {
        if (filePath == null) return 0;
        SharedPreferences sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return sp.getInt(KEY_PLAY_PREFIX + filePath.hashCode(), 0);
    }

    public static int incrementPlayCount(Context context, String filePath) {
        if (filePath == null) return 0;
        SharedPreferences sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String key = KEY_PLAY_PREFIX + filePath.hashCode();
        int next = sp.getInt(key, 0) + 1;
        sp.edit().putInt(key, next).apply();
        return next;
    }

    public static String getCachedSongsJson(Context context) {
        SharedPreferences sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return sp.getString(KEY_CACHED_SONGS, "[]");
    }

    public static void saveCachedSongsJson(Context context, String json) {
        if (json == null) return;
        SharedPreferences sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        sp.edit().putString(KEY_CACHED_SONGS, json).apply();
    }

    public static JSONArray toJsonArray(List<SongItem> items) {
        JSONArray arr = new JSONArray();
        if (items != null) {
            for (SongItem item : items) {
                arr.put(item.toJson());
            }
        }
        return arr;
    }

    /**
     * Scans ALL audio files on device storage (DURATION >= 1000ms).
     * Never uses ALBUM_ID for artwork — per-filePath MediaMetadataRetriever is used lazily.
     */
    public static List<SongItem> scanAllAudio(Context context) {
        List<SongItem> results = new ArrayList<>();
        SharedPreferences sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

        String[] projection = new String[]{
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DATE_ADDED,
                MediaStore.Audio.Media.DATE_MODIFIED,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Audio.Media.SIZE
        };

        String selection = MediaStore.Audio.Media.DURATION + " >= ?";
        String[] selectionArgs = new String[]{"1000"};
        String sortOrder = MediaStore.Audio.Media.TITLE + " COLLATE NOCASE ASC";

        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
            );
            if (cursor == null) return results;

            int idCol = cursor.getColumnIndex(MediaStore.Audio.Media._ID);
            if (idCol < 0) return results;
            int dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA);
            int titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE);
            int artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST);
            int albumCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM);
            int durCol = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION);
            int addedCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED);
            int modCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED);
            int displayCol = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME);
            int bucketCol = cursor.getColumnIndex(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME);

            while (cursor.moveToNext()) {
                long id = cursor.getLong(idCol);
                Uri contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id
                );
                String uriStr = contentUri.toString();

                String dataPath = dataCol >= 0 ? cursor.getString(dataCol) : null;
                String displayName = displayCol >= 0 ? cursor.getString(displayCol) : null;
                String keyPath = (dataPath != null && !dataPath.isEmpty()) ? dataPath : uriStr;

                String title = titleCol >= 0 ? cursor.getString(titleCol) : null;
                if (title == null || title.trim().isEmpty() || "<unknown>".equalsIgnoreCase(title)) {
                    if (displayName != null && !displayName.isEmpty()) {
                        title = displayName.replaceFirst("\\.[^.]+$", "").replace('_', ' ').trim();
                    } else {
                        title = "Audio Track";
                    }
                }

                String artist = artistCol >= 0 ? cursor.getString(artistCol) : null;
                if (artist == null || artist.trim().isEmpty() || "<unknown>".equalsIgnoreCase(artist)) {
                    artist = "Unknown Artist";
                }

                String album = albumCol >= 0 ? cursor.getString(albumCol) : null;
                if (album == null || album.trim().isEmpty() || "<unknown>".equalsIgnoreCase(album)) {
                    album = "Unknown Album";
                }

                String folder = bucketCol >= 0 ? cursor.getString(bucketCol) : null;
                if ((folder == null || folder.trim().isEmpty()) && dataPath != null && !dataPath.isEmpty()) {
                    File parent = new File(dataPath).getParentFile();
                    if (parent != null) folder = parent.getName();
                }
                if (folder == null || folder.trim().isEmpty()) {
                    folder = "Music";
                }

                long durationMs = durCol >= 0 ? cursor.getLong(durCol) : 0L;
                long dateAdded = addedCol >= 0 ? cursor.getLong(addedCol) : 0L;
                long modSec = modCol >= 0 ? cursor.getLong(modCol) : 0L;
                long lastMod = modSec > 0 ? modSec * 1000L : System.currentTimeMillis();

                if (dataPath != null && !dataPath.isEmpty()) {
                    File f = new File(dataPath);
                    if (f.exists()) {
                        lastMod = Math.max(lastMod, f.lastModified());
                    }
                }

                int plays = sp.getInt(KEY_PLAY_PREFIX + keyPath.hashCode(), 0);
                rememberUri(keyPath, uriStr);

                results.add(new SongItem(
                        keyPath,
                        uriStr,
                        title,
                        artist,
                        album,
                        folder,
                        durationMs,
                        dateAdded,
                        plays,
                        lastMod
                ));
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }

        // Persist small snapshot when library is reasonable size for instant warm boot
        if (results.size() <= 5000) {
            saveCachedSongsJson(context, toJsonArray(results).toString());
        }
        return results;
    }

    /**
     * Extracts raw embedded cover bytes strictly by unique filePath (or its content:// URI).
     * Returns null when the audio file genuinely has no embedded picture.
     */
    public static byte[] extractEmbeddedArtwork(Context context, String filePath) {
        if (filePath == null || filePath.isEmpty()) return null;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            if (filePath.startsWith("content://")) {
                retriever.setDataSource(context, Uri.parse(filePath));
            } else {
                File f = new File(filePath);
                if (f.exists() && f.canRead()) {
                    retriever.setDataSource(filePath);
                } else {
                    String uriStr = lookupContentUri(filePath);
                    if (uriStr != null) {
                        retriever.setDataSource(context, Uri.parse(uriStr));
                    } else {
                        return null;
                    }
                }
            }
            byte[] pic = retriever.getEmbeddedPicture();
            if (pic != null && pic.length > 0) {
                return pic;
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Throwable ignored) {}
        }
    }

    public static String detectImageMime(byte[] bytes) {
        if (bytes != null && bytes.length >= 8) {
            // PNG signature: 89 50 4E 47
            if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) {
                return "image/png";
            }
            // WEBP signature: RIFF....WEBP
            if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
                return "image/webp";
            }
        }
        return "image/jpeg";
    }
}
