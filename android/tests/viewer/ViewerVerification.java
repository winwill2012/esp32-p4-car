package io.welinklab.p4car;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.FutureTask;

/** Emulator-only regression test for the unmodified debug APK. Never connect to a car. */
public final class ViewerVerification extends Instrumentation {
    private static final String IP = "127.0.0.1";
    private static final String ORIGIN = "https://" + IP;
    private Activity activity;
    private Object rtc;
    private Handler main;
    private Runnable retry;
    private String token;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }

    private static void check(boolean ok, String description) {
        if (!ok) throw new AssertionError(description);
    }

    private static Field field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Object read(Object target, String name) throws Exception {
        return field(target, name).get(target);
    }

    private static Object invoke(Object target, String name, Object... args) throws Exception {
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < types.length; i++) types[i] = args[i].getClass();
        Method method = target.getClass().getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(target, args);
    }

    private interface Step { void run() throws Exception; }

    private void step(Step action) throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> { action.run(); return null; });
        runOnMainSync(task);
        task.get();
    }

    private Object socket() throws Exception {
        return read(rtc, "socket");
    }

    private void background() throws Exception {
        callActivityOnPause(activity);
        callActivityOnStop(activity);
        check(socket() == null && !main.hasCallbacks(retry), "background retained socket or retry");
    }

    private void resume() {
        callActivityOnRestart(activity);
        callActivityOnStart(activity);
        callActivityOnResume(activity);
    }

    private void checkHandshake() throws Exception {
        Object ws = socket();
        check(ws != null, "missing handshake");
        Object request = invoke(ws, "request");
        String value = (String) invoke(request, "header", "X-P4-Resume");
        check(value != null && value.matches("[a-f0-9]{64}"), "invalid resume header");
        if (token == null) token = value;
        check(token.equals(value), "resume token changed");
        check(ORIGIN.equals(invoke(request, "header", "Origin")), "wrong origin");
        String url = invoke(request, "url").toString();
        check(url.startsWith(ORIGIN + "/p4-intercom/rtc/browser") && !url.contains(value), "unexpected URL");
        check(!value.equals(invoke(rtc, "resumeToken", "https://127.0.0.2")), "token reused across origins");
        Object http = read(rtc, "http");
        check(!(Boolean) invoke(http, "followRedirects") && !(Boolean) invoke(http, "followSslRedirects"),
                "redirects enabled");
    }

    private void simulateClose(int code) throws Exception {
        // Keep the actual listener, replace only the socket identity. This also
        // tests that the cancelled loopback handshake's late failure is ignored.
        Object real = socket();
        Object observer = read(real, "listener");
        Field owner = field(rtc, "socket");
        Class<?> api = owner.getType();
        Object closed = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api},
                (proxy, method, args) -> {
                    check("close".equals(method.getName()), "unexpected callback " + method.getName());
                    return true;
                });
        owner.set(rtc, closed);
        invoke(real, "cancel");
        Method onClosing = observer.getClass().getDeclaredMethod("onClosing", api, int.class, String.class);
        onClosing.setAccessible(true);
        onClosing.invoke(observer, closed, code, "test");
    }

    private void exercise() throws Exception {
        step(() -> {
            rtc = read(activity, "rtc");
            main = (Handler) read(rtc, "main");
            retry = (Runnable) read(rtc, "connectAgain");
            background();
            resume();
            checkHandshake();
            Object first = socket();
            callActivityOnPause(activity);
            callActivityOnResume(activity);
            check(socket() == first, "permission pause replaced the connection");
            background();
            check((Boolean) invoke(read(first, "call"), "isCanceled"), "pending handshake survived stop");
            resume();
            checkHandshake();
            simulateClose(4001);
        });
        step(() -> {
            check(socket() == null && main.hasCallbacks(retry), "busy response did not schedule retry");
            background();
            resume();
            checkHandshake();
            simulateClose(4002);
        });
        step(() -> {
            check(socket() == null && !main.hasCallbacks(retry), "superseded client scheduled a retry");
            background();
            resume();
            check(socket() == null, "resume reclaimed a superseded connection");
            invoke(rtc, "retryFromPreview");
            checkHandshake();
            invoke(activity, "showSettings");
            check(socket() == null, "settings retained control");
            background();
            resume();
            check(socket() == null, "settings reacquired control");
            invoke(activity, "showDrive");
            checkHandshake();
            invoke(activity, "toggleCommunication");
            background();
            resume();
            check(socket() == null && !main.hasCallbacks(retry), "manual hang-up was lost");
            invoke(activity, "toggleCommunication");
            checkHandshake();
            invoke(activity, "toggleCommunication");
        });
    }

    @Override public void onStart() {
        Bundle report = new Bundle();
        boolean passed = false;
        try {
            check(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish")
                    || Build.MODEL.contains("sdk_gphone"), "requires an Android emulator");
            Context app = getTargetContext();
            SharedPreferences prefs = app.getSharedPreferences("MainActivity", Context.MODE_PRIVATE);
            String ip = prefs.getString("ip", "");
            check(ip.isEmpty() || IP.equals(ip), "requires an empty or loopback-only test profile");
            check(prefs.edit().putString("ip", IP).putBoolean("recordMode", false).commit(), "test profile");
            activity = startActivitySync(new Intent().setClassName(app, "io.welinklab.p4car.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            waitForIdleSync();
            exercise();
            passed = true;
        } catch (Throwable error) {
            report.putString("error", Log.getStackTraceString(error));
        } finally {
            if (activity != null) runOnMainSync(activity::finish);
        }
        report.putString("verification", passed ? "PASS" : "FAIL");
        finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, report);
    }
}
