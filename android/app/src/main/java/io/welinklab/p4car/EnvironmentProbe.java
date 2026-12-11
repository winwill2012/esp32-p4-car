package io.welinklab.p4car;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.EglRenderer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

final class EnvironmentProbe {
    interface Result { void show(EnvironmentReport report, String error); }

    private static final int FRAME_TIMEOUT_MS = 3000;
    private static final int JPEG_LIMIT = 512 * 1024;
    private static final int RESPONSE_LIMIT = 64 * 1024;
    private static final MediaType JPEG = MediaType.get("image/jpeg");
    private static final String NO_FRAME = "暂时无法抓取摄像头画面，请稍后重试。";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .readTimeout(37, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .build();
    private final NativeVideoView video;
    private Picture pending;

    EnvironmentProbe(NativeVideoView video) { this.video = video; }

    boolean start(ServerProfile profile, Result result) {
        if (pending != null) return false;
        Picture picture = new Picture(profile, result);
        if (!video.captureFrame(picture.frame)) return false;
        pending = picture;
        main.postDelayed(picture.timeout, FRAME_TIMEOUT_MS);
        return true;
    }

    private void frameReceived(Picture picture, Bitmap bitmap) {
        if (pending != picture) {
            if (bitmap != null) bitmap.recycle();
            return;
        }
        picture.awaitingFrame = false;
        main.removeCallbacks(picture.timeout);
        if (bitmap == null) {
            finish(picture, null, NO_FRAME);
            return;
        }
        http.dispatcher().executorService().execute(() -> {
            byte[] jpeg = null;
            try (ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, 84, bytes)) {
                    if (bytes.size() > JPEG_LIMIT) {
                        bytes.reset();
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 65, bytes);
                    }
                    if (bytes.size() > 0 && bytes.size() <= JPEG_LIMIT) jpeg = bytes.toByteArray();
                }
            } catch (IOException | RuntimeException ignored) {
                // A failed encoding leaves no image to upload.
            } finally {
                bitmap.recycle();
            }
            byte[] captured = jpeg;
            main.post(() -> upload(picture, captured));
        });
    }

    private void upload(Picture picture, byte[] jpeg) {
        if (pending != picture) return;
        if (jpeg == null) {
            finish(picture, null, "照片压缩失败，请重试。");
            return;
        }
        Request request = new Request.Builder().url(picture.profile.environmentUrl())
                .post(RequestBody.create(jpeg, JPEG))
                .build();
        picture.upload = http.newCall(request);
        picture.upload.enqueue(new Callback() {
            @Override public void onFailure(Call call, IOException error) {
                main.post(() -> finish(picture, null, "环境探测连接超时或中断，请重试。"));
            }

            @Override public void onResponse(Call call, Response response) {
                EnvironmentReport report = null;
                String error = response.code() == 404 ? "当前服务器未提供环境探测功能。"
                        : "环境探测暂不可用，请稍后重试。";
                try (response) {
                    JSONObject payload = new JSONObject(response.peekBody(RESPONSE_LIMIT).string());
                    if (response.isSuccessful()) {
                        EnvironmentReport result = EnvironmentReport.from(payload);
                        if (result.hasSections() || !result.text().isEmpty()) report = result;
                        else error = "本次环境探测没有可展示的内容，请重新拍摄。";
                    } else {
                        String detail = payload.optString("error", "").trim();
                        if (!detail.isEmpty()) error = detail;
                    }
                } catch (IOException | JSONException ignored) {
                    // Keep the status-based error if the server returned no usable JSON.
                }
                EnvironmentReport result = report;
                String failure = error;
                main.post(() -> finish(picture, result, result == null ? failure : null));
            }
        });
    }

    private void finish(Picture picture, EnvironmentReport report, String error) {
        if (pending != picture) return;
        cancel();
        picture.result.show(report, error);
    }

    void cancel() {
        Picture picture = pending;
        if (picture == null) return;
        pending = null;
        main.removeCallbacks(picture.timeout);
        if (picture.awaitingFrame) video.cancelCapture(picture.frame);
        if (picture.upload != null) picture.upload.cancel();
    }

    void release() {
        cancel();
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    private final class Picture {
        final ServerProfile profile;
        final Result result;
        final EglRenderer.FrameListener frame = bitmap -> main.post(() -> frameReceived(this, bitmap));
        final Runnable timeout = () -> finish(this, null, NO_FRAME);
        boolean awaitingFrame = true;
        Call upload;

        Picture(ServerProfile profile, Result result) {
            this.profile = profile;
            this.result = result;
        }
    }
}
