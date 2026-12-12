package io.welinklab.p4car;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Keeps incomplete movies out of the gallery until the MP4 index has been written. */
final class RecordingFile implements AutoCloseable {
    private static final String DIRECTORY = Environment.DIRECTORY_MOVIES + "/P4Car";
    private static final String MIME = "video/mp4";
    private final String name = "P4Car_" + LocalDateTime.now()
            .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS", Locale.ROOT)) + ".mp4";
    private final Context context;
    private final ContentResolver resolver;
    private Uri pending;
    private File legacy;
    private MediaMuxer muxer;

    RecordingFile(Context context) {
        this.context = context;
        resolver = context.getContentResolver();
    }

    MediaMuxer open() throws IOException {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Video.Media.MIME_TYPE, MIME);
                values.put(MediaStore.Video.Media.RELATIVE_PATH, DIRECTORY);
                values.put(MediaStore.Video.Media.IS_PENDING, 1);
                pending = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
                if (pending == null) throw new IOException("MediaStore insert failed");
                try (ParcelFileDescriptor file = resolver.openFileDescriptor(pending, "rw")) {
                    if (file == null) throw new IOException("Cannot open MediaStore output");
                    muxer = new MediaMuxer(file.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                }
            } else {
                File directory = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MOVIES), "P4Car");
                if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("No Movies folder");
                File output = new File(directory, name + ".tmp");
                if (!output.createNewFile()) throw new IOException("Cannot create movie");
                legacy = output;
                muxer = new MediaMuxer(output.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            }
            return muxer;
        } catch (IOException | RuntimeException error) {
            throw new IOException("无法创建视频，请检查存储权限和可用空间。", error);
        }
    }

    String publish() throws IOException {
        try {
            muxer.stop();
            muxer.release();
            muxer = null;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.IS_PENDING, 0);
                if (resolver.update(pending, values, null, null) != 1) throw new IOException("Publish failed");
                pending = null;
            } else {
                File video = new File(legacy.getParentFile(), name);
                if (video.exists() || !legacy.renameTo(video)) throw new IOException("Cannot rename movie");
                legacy = null;
                try {
                    MediaScannerConnection.scanFile(context, new String[]{video.getPath()}, new String[]{MIME}, null);
                } catch (RuntimeException error) {
                    // The file is complete even when the legacy gallery cannot refresh immediately.
                    Log.w("RecordingFile", "Cannot scan saved movie", error);
                }
            }
            return DIRECTORY + "/" + name;
        } catch (IOException | RuntimeException error) {
            throw new IOException("视频保存失败，请检查可用空间。", error);
        }
    }

    @Override public void close() {
        if (muxer != null) {
            try { muxer.release(); }
            catch (RuntimeException error) { Log.w("RecordingFile", "Cannot release muxer", error); }
        }
        try {
            if (pending != null) resolver.delete(pending, null, null);
            if (legacy != null && !legacy.delete()) Log.w("RecordingFile", "Cannot remove temporary movie");
        } catch (RuntimeException error) {
            Log.w("RecordingFile", "Cannot remove incomplete movie", error);
        }
    }
}
