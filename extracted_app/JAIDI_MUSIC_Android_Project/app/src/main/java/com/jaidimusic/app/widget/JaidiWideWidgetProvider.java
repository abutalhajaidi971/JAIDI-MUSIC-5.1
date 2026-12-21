package com.jaidimusic.app.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.widget.RemoteViews;

import com.jaidimusic.app.MainActivity;
import com.jaidimusic.app.R;
import com.jaidimusic.app.service.MusicPlaybackService;

public class JaidiWideWidgetProvider extends AppWidgetProvider {

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        updateAllWidgets(context, "JAIDI MUSIC", "Offline Audio Player", null, false);
    }

    public static void updateAllWidgets(
            Context context,
            String title,
            String artist,
            Bitmap art,
            boolean isPlaying
    ) {
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            ComponentName cn = new ComponentName(context, JaidiWideWidgetProvider.class);
            int[] ids = manager.getAppWidgetIds(cn);
            if (ids == null || ids.length == 0) return;

            for (int id : ids) {
                RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_wide);
                views.setTextViewText(R.id.widget_title, title != null ? title : "JAIDI MUSIC");
                views.setTextViewText(R.id.widget_artist, artist != null ? artist : "Offline Audio Player");
                if (art != null) {
                    views.setImageViewBitmap(R.id.widget_art, art);
                } else {
                    views.setImageViewResource(R.id.widget_art, R.mipmap.ic_launcher);
                }
                views.setImageViewResource(
                        R.id.widget_play_pause,
                        isPlaying ? R.drawable.ic_pause : R.drawable.ic_play
                );

                Intent openIntent = new Intent(context, MainActivity.class);
                openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                views.setOnClickPendingIntent(
                        R.id.widget_root,
                        PendingIntent.getActivity(context, 20, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                );

                views.setOnClickPendingIntent(
                        R.id.widget_prev,
                        serviceIntent(context, MusicPlaybackService.ACTION_PREV, 21)
                );
                views.setOnClickPendingIntent(
                        R.id.widget_play_pause,
                        serviceIntent(context, MusicPlaybackService.ACTION_PLAY_PAUSE, 22)
                );
                views.setOnClickPendingIntent(
                        R.id.widget_next,
                        serviceIntent(context, MusicPlaybackService.ACTION_NEXT, 23)
                );

                manager.updateAppWidget(id, views);
            }
        } catch (Exception ignored) {}
    }

    private static PendingIntent serviceIntent(Context ctx, String action, int code) {
        Intent i = new Intent(ctx, MusicPlaybackService.class);
        i.setAction(action);
        return PendingIntent.getService(ctx, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
