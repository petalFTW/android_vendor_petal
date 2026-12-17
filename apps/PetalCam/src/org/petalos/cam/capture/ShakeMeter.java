/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/**
 * How much the phone is moving right now, from the gyroscope. A smoothed
 * angular speed in rad/s: a braced hand sits around 0.01-0.03, a casual
 * one-handed grip 0.05-0.15, walking well above.
 */
public final class ShakeMeter implements SensorEventListener {

    /** Above this, a single frame is likely to come out soft. */
    public static final float SHAKY = 0.06f;

    private final SensorManager mSensors;
    private final Sensor mGyro;
    private volatile float mLevel;
    private boolean mRunning;

    public ShakeMeter(Context context) {
        mSensors = context.getSystemService(SensorManager.class);
        mGyro = mSensors != null ? mSensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE) : null;
    }

    public boolean available() {
        return mGyro != null;
    }

    public void start() {
        if (!mRunning && mGyro != null) {
            mRunning = mSensors.registerListener(this, mGyro, SensorManager.SENSOR_DELAY_GAME);
        }
    }

    public void stop() {
        if (mRunning) {
            mSensors.unregisterListener(this);
            mRunning = false;
        }
        mLevel = 0f;
    }

    /** Smoothed angular speed in rad/s. 0 when there's no gyro. */
    public float level() {
        return mLevel;
    }

    public boolean isShaky() {
        return mLevel > SHAKY;
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        float x = e.values[0];
        float y = e.values[1];
        float z = e.values[2];
        float speed = (float) Math.sqrt(x * x + y * y + z * z);
        // ~150 ms memory at the game rate
        mLevel += (speed - mLevel) * 0.12f;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
