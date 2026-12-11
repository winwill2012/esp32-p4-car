package io.welinklab.p4car;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

final class TiltSteering {
    private static final int[] SENSOR_TYPES = {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER
    };
    private static final int SAMPLE_PERIOD_US = 20_000;
    private static final long COMMAND_PERIOD_MS = 50;
    private static final long KEEPALIVE_MS = 150;
    private static final long STALE_SAMPLE_NS = 200_000_000;
    private static final double DEAD_ZONE_DEGREES = 4;
    private static final double FULL_TURN_DEGREES = 32;

    private final SensorManager sensors;
    private final IntSupplier displayRotation;
    private final IntConsumer onPosition;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final float[] matrix = new float[9];
    private final Runnable sendTick = this::sendPosition;

    private Subscription subscription;
    private int rotation;
    private long acceptSamplesFrom;
    private long lastSampleAt;
    private double centerAngle;
    private double filteredAngle;
    private int lastPosition;
    private long lastCommandAt;

    TiltSteering(Context context, IntSupplier displayRotation, IntConsumer onPosition) {
        sensors = context.getSystemService(SensorManager.class);
        this.displayRotation = displayRotation;
        this.onPosition = onPosition;
    }

    boolean isAvailable() {
        if (sensors == null) return false;
        for (int type : SENSOR_TYPES) {
            if (sensors.getDefaultSensor(type) != null) return true;
        }
        return false;
    }

    boolean start() {
        if (subscription != null) return true;
        if (sensors == null) return false;
        for (int type : SENSOR_TYPES) {
            Sensor sensor = sensors.getDefaultSensor(type);
            if (sensor == null) continue;
            Subscription candidate = new Subscription(sensor);
            if (!sensors.registerListener(candidate, sensor, SAMPLE_PERIOD_US, handler)) continue;
            subscription = candidate;
            rotation = displayRotation.getAsInt();
            resetCalibration(SystemClock.elapsedRealtimeNanos());
            emit(0);
            if (subscription == candidate) handler.postDelayed(sendTick, COMMAND_PERIOD_MS);
            return subscription == candidate;
        }
        return false;
    }

    void stop() {
        Subscription active = subscription;
        if (active == null) return;
        subscription = null;
        handler.removeCallbacks(sendTick);
        sensors.unregisterListener(active);
        resetCalibration(SystemClock.elapsedRealtimeNanos());
        emit(0);
    }

    void recenter() {
        if (subscription == null) return;
        rotation = displayRotation.getAsInt();
        resetCalibration(SystemClock.elapsedRealtimeNanos());
        emit(0);
    }

    private void resetCalibration(long acceptFrom) {
        acceptSamplesFrom = acceptFrom;
        lastSampleAt = 0;
        centerAngle = 0;
        filteredAngle = 0;
    }

    private void acceptSample(Subscription source, SensorEvent event) {
        if (subscription != source || event.values.length < 3) return;
        if (displayRotation.getAsInt() != rotation) {
            recenter();
            return;
        }
        long timestamp = event.timestamp;
        long now = SystemClock.elapsedRealtimeNanos();
        if (timestamp < acceptSamplesFrom || timestamp <= lastSampleAt ||
                now - timestamp > STALE_SAMPLE_NS || timestamp > now + COMMAND_PERIOD_MS * 1_000_000) return;

        float[] values = event.values;
        int type = source.sensor.getType();
        double angle;
        if (type == Sensor.TYPE_GAME_ROTATION_VECTOR || type == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(matrix, values);
            angle = tiltAngle(matrix[6], matrix[7], matrix[8], rotation);
        } else {
            double length = Math.hypot(Math.hypot(values[0], values[1]), values[2]);
            if (length < 8.0 || length > 11.6) return;
            angle = tiltAngle(values[0], values[1], values[2], rotation);
        }
        if (!Double.isFinite(angle)) return;

        long sampleInterval = timestamp - lastSampleAt;
        if (lastSampleAt == 0 || sampleInterval > STALE_SAMPLE_NS) {
            if (lastPosition != 0) emit(0);
            if (subscription != source || acceptSamplesFrom > timestamp) return;
            centerAngle = angle;
            filteredAngle = angle;
        } else {
            double smoothingNs = type == Sensor.TYPE_ACCELEROMETER ? 120_000_000.0 : 38_000_000.0;
            double weight = sampleInterval / (sampleInterval + smoothingNs);
            filteredAngle += weight * (angle - filteredAngle);
        }
        lastSampleAt = timestamp;
    }

    private void sendPosition() {
        Subscription active = subscription;
        if (active == null) return;
        long now = SystemClock.elapsedRealtimeNanos();
        if (displayRotation.getAsInt() != rotation) {
            recenter();
        } else if (lastSampleAt != 0 && now - lastSampleAt > STALE_SAMPLE_NS) {
            resetCalibration(now);
            if (lastPosition != 0) emit(0);
        } else if (lastSampleAt != 0) {
            int position = steeringPosition(filteredAngle - centerAngle);
            if (position != lastPosition || (position != 0 &&
                    SystemClock.uptimeMillis() - lastCommandAt >= KEEPALIVE_MS)) {
                emit(position);
            }
        }
        if (subscription == active) handler.postDelayed(sendTick, COMMAND_PERIOD_MS);
    }

    private void emit(int position) {
        lastPosition = position;
        lastCommandAt = SystemClock.uptimeMillis();
        onPosition.accept(position);
    }

    private static double tiltAngle(double upX, double upY, double upZ, int rotation) {
        // World up projected onto screen right, using the same axes as the Android display remap.
        // A lowered right edge points down and has a negative projection, so steering is positive.
        return switch (rotation) {
            case Surface.ROTATION_90 -> Math.toDegrees(Math.atan2(upY, Math.hypot(upX, upZ)));
            case Surface.ROTATION_180 -> Math.toDegrees(Math.atan2(upX, Math.hypot(upY, upZ)));
            case Surface.ROTATION_270 -> Math.toDegrees(Math.atan2(-upY, Math.hypot(upX, upZ)));
            default -> Math.toDegrees(Math.atan2(-upX, Math.hypot(upY, upZ)));
        };
    }

    private static int steeringPosition(double angle) {
        double magnitude = (Math.abs(angle) - DEAD_ZONE_DEGREES) / (FULL_TURN_DEGREES - DEAD_ZONE_DEGREES);
        long percent = Math.round(Math.max(0, Math.min(1, magnitude)) * 100);
        return (int) Math.copySign(percent, angle);
    }

    private final class Subscription implements SensorEventListener {
        private final Sensor sensor;

        private Subscription(Sensor sensor) {
            this.sensor = sensor;
        }

        @Override public void onSensorChanged(SensorEvent event) {
            acceptSample(this, event);
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
    }
}
