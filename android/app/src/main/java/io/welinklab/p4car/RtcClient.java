package io.welinklab.p4car;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RTCStats;
import org.webrtc.RtpSender;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.VideoTrack;
import org.webrtc.audio.AudioProcessingComponentOptions;
import org.webrtc.audio.AudioProcessingMode;
import org.webrtc.audio.AudioProcessingOptions;
import org.webrtc.audio.AudioProcessingOptionsResult;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.security.cert.CertificateException;
import java.security.cert.CertPathValidatorException;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

final class RtcClient {
    enum Microphone { OFF, STARTING, ON }
    enum Connection { IDLE, CONNECTING, LIVE }

    interface Listener {
        void connection(String message, Connection state);
        void steering(boolean enabled);
        void motor(boolean enabled);
        void lights(boolean ready, boolean headlight, boolean pending);
        void help(boolean ready, boolean pending);
        void helpResult(String message);
        void audio(boolean ready, boolean speaker, Microphone microphone);
        void quality(boolean standard, boolean canSwitch);
        void microphoneError(boolean resetAudio);
    }

    private static final int DIRECT_OFFER_TIMEOUT = 6500;
    private static final int RELAY_OFFER_TIMEOUT = 18000;
    private static final int ICE_GATHER_TIMEOUT = 6500;
    private static final int EMPTY_CANDIDATE_GRACE_MS = 400;
    private static final int DIRECT_CANDIDATE_GRACE_MS = 120;
    private static final int FIRST_ICE_CHECK_MS = 6000;
    private static final int RECOVERY_CHECK_MS = 4500;
    private static final int MIC_START_TIMEOUT = 3500;
    private static final int HELP_ACK_TIMEOUT = 4500;
    private static final String REPLACED_MESSAGE = "本机已在新会话连接，点此重试";
    private static boolean webrtcInitialized;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build();
    private final SharedPreferences resumeTokens;
    private final Listener listener;
    private final NativeVideoView video;
    private final EglBase egl;
    private final JavaAudioDeviceModule audioDevice;
    private final PeerConnectionFactory factory;
    private final AudioManager audioManager;
    private final Runnable connectAgain = this::openSocket;
    private final Runnable microphoneTimeout = () -> failMicrophone(true);
    private final AtomicInteger pendingCapture = new AtomicInteger();
    private final AtomicBoolean enablePhysicalCapture = new AtomicBoolean();
    private final TalkbackEchoSuppressor talkback = new TalkbackEchoSuppressor();
    private ServerProfile profile;
    private ServerProfile replaced;
    private boolean retryOnResume;
    private WebSocket socket;
    private Call call;
    private Runnable sessionRetry;
    private boolean socketOpen;
    private long socketStartedAt;
    private boolean relayOnlyRetry;
    private boolean foreground;
    private boolean standard;
    private boolean speaker;
    private Microphone microphone = Microphone.OFF;
    private volatile int captureGeneration;
    private boolean routedAudio;
    private int previousAudioMode;
    private boolean previousSpeakerphone;

    RtcClient(Context context, NativeVideoView video, ServerProfile initial, Listener listener) {
        this.video = video;
        this.listener = listener;
        Context app = context.getApplicationContext();
        resumeTokens = app.getSharedPreferences("viewerResume", Context.MODE_PRIVATE);
        // Socket callbacks are queued on main, so TLS can run while we initialize WebRTC here.
        profile = initial;
        foreground = true;
        openSocket();
        audioManager = app.getSystemService(AudioManager.class);
        if (!webrtcInitialized) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
                    .setEnableInternalTracer(false).createInitializationOptions());
            webrtcInitialized = true;
        }
        egl = EglBase.create();
        video.init(egl.getEglBaseContext());
        audioDevice = JavaAudioDeviceModule.builder(app)
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(AudioFormat.ENCODING_PCM_16BIT)
                .setUseStereoInput(false)
                .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
                .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setPlaybackSamplesReadyCallback(samples -> RecordingAudio.onPlayout(
                        samples.getData(), samples.getSampleRate(), samples.getChannelCount()))
                .setAudioBufferCallback(this::onAudioBuffer)
                .setAudioRecordErrorCallback(new JavaAudioDeviceModule.AudioRecordErrorCallback() {
                    @Override public void onWebRtcAudioRecordInitError(String error) { reportMicError(error); }
                    @Override public void onWebRtcAudioRecordStartError(JavaAudioDeviceModule.AudioRecordStartErrorCode code,
                                                                        String error) { reportMicError(error); }
                    @Override public void onWebRtcAudioRecordError(String error) { reportMicError(error); }
                }).createAudioDeviceModule();
        // SDP negotiation may initialize the input before Android grants mic access.
        audioDevice.setAudioRecordEnabled(false);
        factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioDevice)
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext()))
                .createPeerConnectionFactory();
    }

    void connect(ServerProfile next) {
        if (next.sameAs(profile)) return;
        disconnect();
        profile = next;
        openSocket();
    }

    void retryFromPreview() {
        if (!foreground || profile == null) return;
        // Repeated taps on the loading animation must not discard an in-flight handshake.
        long now = SystemClock.elapsedRealtime();
        if (sessionRetry != null || (call != null && now - call.startedAt < FIRST_ICE_CHECK_MS)) return;
        if (socket != null && !socketOpen && now - socketStartedAt < FIRST_ICE_CHECK_MS) return;
        replaced = null;
        reconnect();
    }

    private void reconnect() {
        ServerProfile next = profile;
        disconnect();
        profile = next;
        openSocket();
    }

    void endCommunication() {
        speaker = false;
        replaced = null;
        disconnect();
    }

    void suspendCommunication() {
        if (profile != null) disconnect();
    }

    private String resumeToken(String origin) {
        // Independent per HTTPS server. Never put this value in a URL or a log.
        String saved = resumeTokens.getString(origin, null);
        if (saved != null && saved.matches("[0-9a-f]{64}")) return saved;
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        StringBuilder token = new StringBuilder(64);
        for (byte b : bytes) {
            token.append(Character.forDigit((b >>> 4) & 15, 16));
            token.append(Character.forDigit(b & 15, 16));
        }
        String value = token.toString();
        resumeTokens.edit().putString(origin, value).apply();
        return value;
    }

    private void openSocket() {
        if (profile == null || socket != null) return;
        if (replaced != null && replaced.ip.equals(profile.ip) && replaced.carId.equals(profile.carId)) {
            listener.connection(REPLACED_MESSAGE, Connection.IDLE);
            return;
        }
        replaced = null;
        retryOnResume = !foreground;
        if (retryOnResume) return;
        socketStartedAt = SystemClock.elapsedRealtime();
        relayOnlyRetry = false;
        listener.connection("正在连接服务器", Connection.CONNECTING);
        Request request = new Request.Builder().url(profile.signalUrl())
                .header("X-P4-Resume", resumeToken(profile.origin()))
                .header("Origin", profile.origin()).header("Sec-WebSocket-Protocol", "p4-v1").build();
        socket = http.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                main.post(() -> { if (socket == ws) socketOpen = true; });
            }
            @Override public void onMessage(WebSocket ws, String message) {
                main.post(() -> { if (socket == ws) receive(message); });
            }
            @Override public void onClosing(WebSocket ws, int code, String reason) {
                main.post(() -> {
                    if (socket != ws) return;
                    if (code == 4002) {
                        // A newer socket owns this session. Never enter a reconnect loop with it.
                        replaced = profile;
                        socketEnded(ws, REPLACED_MESSAGE, Connection.IDLE, 0);
                    } else if (code == 4001) {
                        socketEnded(ws, "已有操作者在线，稍后重试", Connection.IDLE, 3500);
                    } else {
                        socketEnded(ws, "连接已断开，正在重试", Connection.CONNECTING, 1500);
                    }
                });
                ws.close(code, null);
            }
            @Override public void onFailure(WebSocket ws, Throwable error, Response response) {
                boolean denied = response != null && response.code() == 403;
                boolean invalidCertificate = certificateFailure(error);
                String message = invalidCertificate ? "服务器证书校验失败"
                        : denied ? "服务器拒绝连接" : error instanceof SSLException
                        ? "加密连接中断，正在重试" : "服务器连接失败，正在重试";
                boolean retry = !denied && !invalidCertificate;
                main.post(() -> socketEnded(ws, message, retry ? Connection.CONNECTING : Connection.IDLE, retry ? 2000 : 0));
            }
        });
    }

    private static boolean certificateFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLPeerUnverifiedException || cause instanceof CertificateException
                    || cause instanceof CertPathValidatorException) return true;
        }
        return false;
    }

    private void socketEnded(WebSocket ws, String message, Connection state, int retryMs) {
        if (socket != ws) return;
        socket = null;
        socketOpen = false;
        cancelSessionRetry();
        closeCall();
        listener.connection(message, state);
        if (retryMs > 0) main.postDelayed(connectAgain, retryMs);
    }

    private void receive(String data) {
        JSONObject message;
        try { message = new JSONObject(data); }
        catch (JSONException ignored) { return; }
        String type = message.optString("type");
        if ("offline".equals(type)) {
            cancelSessionRetry();
            closeCall();
            relayOnlyRetry = false;
            listener.connection("小车离线", Connection.IDLE);
            return;
        }
        if ("ready".equals(type)) {
            begin(message);
            return;
        }
        Call active = call;
        if (active == null || !active.id.equals(message.optString("id"))) return;
        switch (type) {
            case "offer": offer(active, message.optString("sdp")); break;
            case "candidate": {
                IceCandidate candidate = new IceCandidate("", 0, message.optString("candidate"));
                if (active.remoteSet) active.peer.addIceCandidate(candidate);
                else active.remoteCandidates.add(candidate);
                break;
            }
            case "steering-ready":
                active.steering = true;
                listener.steering(active.connected);
                break;
            case "motor-ready":
                active.motor = true;
                listener.motor(active.connected);
                break;
            case "lights-ready":
                active.lights = true;
                updateLights();
                break;
            case "headlight-state":
                if (!active.lights) break;
                active.headlight = message.optBoolean("on");
                active.headlightPending = false;
                main.removeCallbacks(active.headlightTimeout);
                updateLights();
                break;
            case "help-ready":
                active.supportsHelp = true;
                updateHelp();
                break;
            case "help-ack":
                finishHelp(active, "小车已收到求助播报请求。");
                break;
            case "help-unavailable":
                finishHelp(active, "小车暂时无法播放求助语音，请稍后重试。");
                break;
            case "video-quality":
                standard = "sd".equals(message.optString("quality"));
                listener.quality(standard, !"hd-only".equals(message.optString("quality")));
                break;
            case "failed": restart(active, true); break;
        }
    }

    private void begin(JSONObject message) {
        cancelSessionRetry();
        closeCall();
        List<PeerConnection.IceServer> stun = servers(message.optJSONArray("stunServers"));
        List<PeerConnection.IceServer> turn = servers(message.optJSONArray("iceServers"));
        boolean direct = profile.directOnly || turn.isEmpty();
        if (direct && stun.isEmpty()) {
            listener.connection("服务器缺少视频连接配置", Connection.IDLE);
            return;
        }
        List<PeerConnection.IceServer> candidates = new ArrayList<>();
        if (direct || !relayOnlyRetry) candidates.addAll(stun);
        if (!direct) candidates.addAll(turn);
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(candidates);
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        config.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        // Android may report no interfaces while the network monitor starts. In that case
        // let STUN/TURN use the system's default route instead of returning an empty SDP.
        config.enableIceGatheringOnAnyAddressPorts = true;
        // The P4 accepts UDP ICE candidates. This still allows TURN over TCP to the server.
        config.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED;
        config.iceTransportsType = !direct && relayOnlyRetry
                ? PeerConnection.IceTransportsType.RELAY : PeerConnection.IceTransportsType.ALL;
        Call active = new Call(message.optString("id"), direct, config);
        call = active;
        listener.connection("正在连接小车", Connection.CONNECTING);
        if (!send(object("type", "start", "id", active.id, "mode", direct ? "direct" : "relay",
                "quality", standard ? "sd" : "hd"))) {
            reconnect();
            return;
        }
        active.peer = factory.createPeerConnection(config, new PeerEvents(active));
        if (active.peer == null) {
            restart(active, true);
            return;
        }
        active.peer.setAudioRecording(false);
        active.peer.setAudioPlayout(false);
        main.postDelayed(active.watchdog, direct ? DIRECT_OFFER_TIMEOUT : RELAY_OFFER_TIMEOUT);
    }

    private static List<PeerConnection.IceServer> servers(JSONArray entries) {
        List<PeerConnection.IceServer> result = new ArrayList<>();
        if (entries == null) return result;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) continue;
            JSONArray list = entry.optJSONArray("urls");
            List<String> urls = new ArrayList<>();
            if (list != null) {
                for (int j = 0; j < list.length(); j++) {
                    String uri = list.optString(j);
                    if (!uri.isEmpty()) urls.add(uri);
                }
            } else if (!entry.optString("urls").isEmpty()) urls.add(entry.optString("urls"));
            if (!urls.isEmpty()) result.add(PeerConnection.IceServer.builder(urls)
                    .setUsername(entry.optString("username")).setPassword(entry.optString("credential")).createIceServer());
        }
        return result;
    }

    private void offer(Call active, String sdp) {
        if (active.answering || !sdp.startsWith("v=0")) return;
        active.answering = true;
        logTiming(active, "offer");
        // Match a relay-only P4 offer before gathering. Private host candidates cannot
        // be reached through coturn and can cause the board to reject the pair.
        if (!active.direct && !relayOnlyRetry && sdp.contains(" typ relay")
                && !sdp.contains(" typ host") && !sdp.contains(" typ srflx")) {
            active.config.iceTransportsType = PeerConnection.IceTransportsType.RELAY;
            active.relayOffer = active.peer.setConfiguration(active.config);
        }
        // The P4 finishes ICE later than the phone on TURN. Let it initiate DTLS when ready
        // so its first packet reaches a listening peer. Keep the default role for retries.
        active.passiveDtls = !active.direct && !relayOnlyRetry && sdp.contains("a=setup:actpass")
                && !sdp.contains("a=setup:active") && !sdp.contains("a=setup:passive");
        active.peer.setRemoteDescription(new AnswerObserver(active) {
            @Override public void onSetSuccess() { main.post(() -> prepareAnswer(active)); }
        }, new SessionDescription(SessionDescription.Type.OFFER, sdp));
    }

    private void prepareAnswer(Call active) {
        if (call != active) return;
        active.remoteSet = true;
        for (IceCandidate candidate : active.remoteCandidates) active.peer.addIceCandidate(candidate);
        active.remoteCandidates.clear();
        for (RtpTransceiver transceiver : active.peer.getTransceivers()) {
            if (transceiver.getMediaType() == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO) {
                transceiver.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV);
                active.microphoneSender = transceiver.getSender();
            }
        }
        active.peer.createAnswer(new AnswerObserver(active) {
            @Override public void onCreateSuccess(SessionDescription description) {
                main.post(() -> {
                    if (call != active) return;
                    SessionDescription answer = active.passiveDtls
                            ? new SessionDescription(description.type,
                                    description.description.replace("a=setup:active", "a=setup:passive"))
                            : description;
                    active.peer.setLocalDescription(new AnswerObserver(active) {
                        @Override public void onSetSuccess() { main.post(() -> answerSet(active)); }
                    }, answer);
                });
            }
        }, new MediaConstraints());
    }

    private void answerSet(Call active) {
        if (call != active) return;
        active.localSet = true;
        main.removeCallbacks(active.watchdog);
        main.postDelayed(active.iceDeadline, ICE_GATHER_TIMEOUT);
        gather(active);
    }

    private void gather(Call active) {
        if (call != active || !active.localSet || active.answerSent) return;
        SessionDescription local = active.peer.getLocalDescription();
        if (local == null) return;
        if (active.peer.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
            if (local.description.contains("a=candidate:")) sendAnswer(active);
            else scheduleAnswer(active, EMPTY_CANDIDATE_GRACE_MS);
            return;
        }
        // The P4 takes one answer, without trickle. Wait for all transports on a TURN-only retry.
        if (relayOnlyRetry) return;
        boolean mapped = local.description.contains(" typ srflx");
        boolean relayed = local.description.contains(" typ relay");
        if (active.direct ? mapped : relayed && (mapped || active.relayOffer)) {
            sendAnswer(active);
        } else if (relayed) {
            // UDP/STUN may be blocked. Give a direct candidate a short chance to join the answer.
            scheduleAnswer(active, DIRECT_CANDIDATE_GRACE_MS);
        }
    }

    private void scheduleAnswer(Call active, int graceMs) {
        if (active.graceScheduled) return;
        active.graceScheduled = true;
        main.postDelayed(active.iceDeadline, graceMs);
    }

    private void sendAnswer(Call active) {
        if (call != active || active.answerSent) return;
        SessionDescription local = active.peer.getLocalDescription();
        if (local == null || !local.description.contains("a=candidate:")) {
            // With no candidates the board cannot connect. Retry without spending the ICE watchdog.
            logTiming(active, "no ICE candidates");
            restart(active, true);
            return;
        }
        active.answerSent = true;
        main.removeCallbacks(active.iceDeadline);
        if (!send(object("type", "answer", "id", active.id, "sdp", local.description))) {
            reconnect();
            return;
        }
        logTiming(active, "answer");
        if (!active.connected) {
            main.postDelayed(active.watchdog, active.direct ? 7500 : 14000);
            if (!active.direct && !relayOnlyRetry) main.postDelayed(active.iceCheck, FIRST_ICE_CHECK_MS);
        }
    }

    private void checkInitialIce(Call active) {
        if (call != active || active.connected) return;
        // Keep the full DTLS window once a path works. Only accelerate an unresponsive first attempt.
        PeerConnection.IceConnectionState state = active.peer.iceConnectionState();
        if (state == PeerConnection.IceConnectionState.NEW || state == PeerConnection.IceConnectionState.CHECKING) {
            restart(active, true);
        }
    }

    private void peerState(Call active, PeerConnection.PeerConnectionState state) {
        if (call != active) return;
        if (state == PeerConnection.PeerConnectionState.CONNECTED) {
            active.connected = true;
            main.removeCallbacks(active.iceCheck);
            main.removeCallbacks(active.watchdog);
            main.removeCallbacks(active.recoveryCheck);
            active.interruption++;
            listener.connection("实时画面", Connection.LIVE);
            logTiming(active, "connected");
            if (!active.direct) reportSelectedPath(active, 3);
            listener.steering(active.steering);
            listener.motor(active.motor);
            updateLights();
            updateHelp();
            updateAudio();
        } else if (state == PeerConnection.PeerConnectionState.DISCONNECTED) {
            main.removeCallbacks(active.iceCheck);
            neutral(active);
            active.connected = false;
            listener.steering(false);
            listener.motor(false);
            updateLights();
            finishHelp(active, "连接已断开，未收到小车确认。");
            listener.connection("连接波动，正在恢复", Connection.CONNECTING);
            setMicrophone(false);
            main.removeCallbacks(active.watchdog);
            main.removeCallbacks(active.recoveryCheck);
            int interruption = ++active.interruption;
            active.recoveryBytes = -1;
            active.peer.getStats(report -> main.post(() -> {
                if (call == active && active.interruption == interruption) {
                    active.recoveryBytes = inboundBytes(report.getStatsMap());
                }
            }));
            main.postDelayed(active.recoveryCheck, RECOVERY_CHECK_MS);
            main.postDelayed(active.watchdog, 2 * RECOVERY_CHECK_MS);
        } else if (state == PeerConnection.PeerConnectionState.FAILED) restart(active, true);
    }

    private static long inboundBytes(Map<String, RTCStats> stats) {
        long bytes = 0;
        for (RTCStats stream : stats.values()) {
            if (!"inbound-rtp".equals(stream.getType())) continue;
            Object received = stream.getMembers().get("bytesReceived");
            if (received instanceof Number) bytes += ((Number) received).longValue();
        }
        return bytes;
    }

    private void checkInterruptedMedia(Call active) {
        if (call != active || active.connected) return;
        int interruption = active.interruption;
        active.peer.getStats(report -> main.post(() -> {
            if (call != active || active.interruption != interruption) return;
            if (active.recoveryBytes < 0 || inboundBytes(report.getStatsMap()) <= active.recoveryBytes) {
                restart(active, true);
            }
        }));
    }

    private void reportSelectedPath(Call active, int checksLeft) {
        if (call != active || !active.connected) return;
        active.peer.getStats(report -> {
            String route = selectedRoute(report.getStatsMap());
            main.post(() -> {
                if (call != active || !active.connected) return;
                if (route != null && !route.equals(active.route)) {
                    active.route = route;
                    logTiming(active, "selected " + route);
                }
                if (checksLeft > 1) main.postDelayed(() -> reportSelectedPath(active, checksLeft - 1), 700);
            });
        });
    }

    private static String selectedRoute(Map<String, RTCStats> stats) {
        for (RTCStats transport : stats.values()) {
            if (!"transport".equals(transport.getType())) continue;
            RTCStats pair = stats.get(transport.getMembers().get("selectedCandidatePairId"));
            if (pair == null) continue;
            RTCStats local = stats.get(pair.getMembers().get("localCandidateId"));
            RTCStats remote = stats.get(pair.getMembers().get("remoteCandidateId"));
            if (local == null || remote == null) continue;
            Object localType = local.getMembers().get("candidateType");
            Object remoteType = remote.getMembers().get("candidateType");
            if (localType == null || remoteType == null) continue;
            return "relay".equals(localType) || "relay".equals(remoteType) ? "TURN" : "P2P";
        }
        return null;
    }

    private static void logTiming(Call active, String phase) {
        Log.i("P4Rtc", phase + " after " + (SystemClock.elapsedRealtime() - active.startedAt) + " ms");
    }

    private void receiveVideo(Call active, MediaStreamTrack track) {
        if (call != active || !(track instanceof VideoTrack)) return;
        if (active.receivedVideo == track) return;
        if (active.receivedVideo != null) active.receivedVideo.removeSink(video);
        active.receivedVideo = (VideoTrack) track;
        active.receivedVideo.addSink(video);
    }

    void sendSteering(int position) {
        Call active = call;
        if (active != null && active.steering) sendDrive(active, "steer", position);
    }

    void sendThrottle(int position) {
        Call active = call;
        if (active == null) return;
        if (active.motor) sendDrive(active, "drive", position);
        else if (active.lights) sendDrive(active, "throttle", Math.min(0, position));
    }

    private void sendDrive(Call active, String type, int position) {
        if (!active.connected || (position != 0 && !foreground)) return;
        if (position != 0 && socket != null && socket.queueSize() > 1024) return;
        send(object("type", type, "id", active.id, "position", position));
    }

    private void neutral(Call active) {
        if (active.steering) sendDrive(active, "steer", 0);
        if (active.motor || active.lights) sendThrottle(0);
    }

    void toggleHeadlight() {
        Call active = call;
        if (active == null || !active.connected || !active.lights || active.headlightPending || !foreground) return;
        if (!send(object("type", "headlight", "id", active.id, "on", !active.headlight))) return;
        active.headlightPending = true;
        updateLights();
        main.postDelayed(active.headlightTimeout, 2000);
    }

    private void updateLights() {
        Call active = call;
        boolean ready = active != null && active.connected && active.lights;
        listener.lights(ready, ready && active.headlight, ready && active.headlightPending);
    }

    void requestHelp() {
        Call active = call;
        if (!foreground || active == null || !active.connected || !active.supportsHelp || active.helpPending) return;
        if (!send(object("type", "request-help", "id", active.id))) {
            listener.helpResult("求助请求发送失败，请稍后重试。");
            return;
        }
        active.helpPending = true;
        updateHelp();
        main.postDelayed(active.helpTimeout, HELP_ACK_TIMEOUT);
    }

    private void updateHelp() {
        Call active = call;
        boolean ready = active != null && active.connected && active.supportsHelp;
        listener.help(ready, ready && active.helpPending);
    }

    private void finishHelp(Call active, String message) {
        boolean wasPending = active.helpPending;
        active.helpPending = false;
        main.removeCallbacks(active.helpTimeout);
        updateHelp();
        if (wasPending && foreground) listener.helpResult(message);
    }

    void setStandard(boolean next) {
        if (standard == next) return;
        standard = next;
        listener.quality(standard, true);
        if (call != null) restart(call, false);
    }

    private void restart(Call active, boolean fallback) {
        if (call != active) return;
        // If TURN-only failed, restore all candidate types on the next attempt.
        relayOnlyRetry = fallback && (active.localSet || active.passiveDtls)
                && !active.direct && !active.relayOffer && !relayOnlyRetry;
        String id = active.id;
        closeCall();
        listener.connection("正在重新建立连接", Connection.CONNECTING);
        cancelSessionRetry();
        sessionRetry = () -> {
            sessionRetry = null;
            if (!send(object("type", "restart", "id", id))) reconnect();
        };
        // A user-requested quality change can reuse signaling immediately.
        if (!fallback) main.post(sessionRetry);
        else if (profile.directOnly) main.postDelayed(sessionRetry, 2500);
        else main.postDelayed(sessionRetry, active.answerSent ? 180 : 1000);
    }

    private void cancelSessionRetry() {
        if (sessionRetry != null) main.removeCallbacks(sessionRetry);
        sessionRetry = null;
    }

    void setForeground(boolean visible) {
        foreground = visible;
        if (visible && retryOnResume) openSocket();
        if (!visible) {
            if (call != null) neutral(call);
            stopMicrophone();
        }
        updateAudio();
    }

    void toggleSpeaker() {
        speaker = !speaker;
        updateAudio();
    }

    boolean isSpeakerEnabled() { return speaker; }

    boolean isMicrophoneRequested() { return microphone != Microphone.OFF; }

    void setMicrophone(boolean enabled) {
        Call active = call;
        if (!enabled) {
            stopMicrophone();
            updateAudio();
            return;
        }
        if (isMicrophoneRequested() || !foreground || active == null || !active.connected || active.microphoneSender == null) return;
        if (audioManager != null && audioManager.isMicrophoneMute()) {
            listener.microphoneError(false);
            return;
        }

        int generation = ++captureGeneration;
        microphone = Microphone.STARTING;
        pendingCapture.set(generation);
        updateAudio();
        try {
            if (active.microphoneTrack == null) {
                active.microphoneSource = factory.createAudioSource(new MediaConstraints());
                active.microphoneTrack = factory.createAudioTrack("p4-phone-mic", active.microphoneSource);
                active.microphoneTrack.setEnabled(false);
                configureSpeech(active.microphoneTrack, false);
                if (!active.microphoneSender.setTrack(active.microphoneTrack, false)) {
                    failMicrophone(true);
                    return;
                }
            }
            // Only the peer controls the recorder. Its native stop joins the capture
            // thread before clearing the JNI buffer. Keep the sender attached across mutes.
            enablePhysicalCapture.set(true);
            active.peer.setAudioRecording(true);
            active.microphoneTrack.setEnabled(true);
            main.postDelayed(microphoneTimeout, MIC_START_TIMEOUT);
        } catch (RuntimeException error) {
            Log.w("P4Rtc", "Could not start microphone", error);
            failMicrophone(true);
        }
    }

    private void stopMicrophone() {
        if (!isMicrophoneRequested()) return;
        microphone = Microphone.OFF;
        enablePhysicalCapture.set(false);
        pendingCapture.set(0);
        captureGeneration++;
        main.removeCallbacks(microphoneTimeout);
        if (call.microphoneTrack != null) call.microphoneTrack.setEnabled(false);
        call.peer.setAudioRecording(false);
        audioDevice.setAudioRecordEnabled(false);
        talkback.reset();
    }

    private void configureSpeech(AudioTrack track, boolean recordingStarted) {
        try {
            AudioProcessingMode mode = AudioProcessingMode.AUTOMATIC;
            if (recordingStarted) {
                // Only a live recording session can tell us if Android actually
                // started the requested effect. Do not stack two local AECs.
                if (Boolean.TRUE.equals(audioDevice.getPlatformAudioProcessingState().echoCancellation.isActive)
                        || factory.getAudioProcessingState().echoCancellation.isSoftwareActive) return;
                mode = AudioProcessingMode.SOFTWARE;
            }
            // Disable auto gain so it cannot amplify residual feedback.
            AudioProcessingOptionsResult result = track.setAudioProcessingOptions(new AudioProcessingOptions(
                    new AudioProcessingComponentOptions(true, mode),
                    new AudioProcessingComponentOptions(true),
                    new AudioProcessingComponentOptions(false),
                    new AudioProcessingComponentOptions(true)));
            if (!result.isSuccess()) Log.w("P4Rtc", "Speech processing request: " + result.code);
        } catch (RuntimeException unavailable) {
            // A vendor audio effect failure must not disable talkback.
            Log.w("P4Rtc", "Using default WebRTC speech processing", unavailable);
        }
    }

    private long onAudioBuffer(ByteBuffer buffer, int format, int channels, int sampleRate, int bytes, long timestamp) {
        if (bytes == 0) {
            // Promote the already-running virtual input on its own capture thread.
            // This keeps the JNI buffer registered and avoids a second recorder owner.
            if (enablePhysicalCapture.getAndSet(false)) audioDevice.setAudioRecordEnabled(true);
            else LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        } else if (bytes == buffer.capacity()) {
            if (format == AudioFormat.ENCODING_PCM_16BIT && channels == 1) {
                talkback.process(buffer, sampleRate, bytes);
            }
            confirmAudioCapture();
        }
        return timestamp;
    }

    private void confirmAudioCapture() {
        if (pendingCapture.get() == 0) return;
        int generation = pendingCapture.getAndSet(0);
        main.post(() -> {
            if (generation != captureGeneration || microphone != Microphone.STARTING) return;
            main.removeCallbacks(microphoneTimeout);
            configureSpeech(call.microphoneTrack, true);
            microphone = Microphone.ON;
            updateAudio();
        });
    }

    private void reportMicError(String error) {
        int generation = captureGeneration;
        Log.w("P4Rtc", "Microphone: " + error);
        main.post(() -> {
            if (generation == captureGeneration && isMicrophoneRequested()) failMicrophone(true);
        });
    }

    private void failMicrophone(boolean resetAudio) {
        if (!isMicrophoneRequested()) return;
        setMicrophone(false);
        listener.microphoneError(resetAudio);
    }

    private void updateAudio() {
        Call active = call;
        boolean connected = active != null && active.connected;
        boolean play = foreground && connected && speaker;
        if (isMicrophoneRequested() || play) routeAudio(true);
        if (active != null && active.peer != null) active.peer.setAudioPlayout(play);
        if (!isMicrophoneRequested() && !play) routeAudio(false);
        listener.audio(connected && active.microphoneSender != null, speaker, microphone);
    }

    @SuppressWarnings("deprecation")
    private void routeAudio(boolean enable) {
        if (audioManager == null || routedAudio == enable) return;
        routedAudio = enable;
        if (enable) {
            previousAudioMode = audioManager.getMode();
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            if (Build.VERSION.SDK_INT >= 31) {
                List<AudioDeviceInfo> devices = audioManager.getAvailableCommunicationDevices();
                boolean external = devices.stream().anyMatch(device -> device.getType() != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                        && device.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
                if (!external) devices.stream().filter(device -> device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                        .findFirst().ifPresent(audioManager::setCommunicationDevice);
            } else {
                previousSpeakerphone = audioManager.isSpeakerphoneOn();
                if (!audioManager.isWiredHeadsetOn() && !audioManager.isBluetoothScoOn()) audioManager.setSpeakerphoneOn(true);
            }
        } else {
            if (Build.VERSION.SDK_INT >= 31) audioManager.clearCommunicationDevice();
            else audioManager.setSpeakerphoneOn(previousSpeakerphone);
            audioManager.setMode(previousAudioMode);
        }
    }

    private boolean send(JSONObject message) {
        return socketOpen && socket != null && socket.send(message.toString());
    }

    private static JSONObject object(String typeKey, String type, String idKey, String id, Object... extra) {
        JSONObject result = new JSONObject();
        try {
            result.put(typeKey, type).put(idKey, id);
            for (int i = 0; i < extra.length; i += 2) result.put((String) extra[i], extra[i + 1]);
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        return result;
    }

    private void closeCall() {
        Call previous = call;
        if (previous != null) {
            neutral(previous);
            stopMicrophone();
            call = null;
            finishHelp(previous, "连接已结束，未收到小车确认。");
            main.removeCallbacks(previous.watchdog);
            main.removeCallbacks(previous.iceCheck);
            main.removeCallbacks(previous.recoveryCheck);
            main.removeCallbacks(previous.iceDeadline);
            main.removeCallbacks(previous.headlightTimeout);
            if (previous.receivedVideo != null) previous.receivedVideo.removeSink(video);
            if (previous.peer != null) previous.peer.dispose();
            if (previous.microphoneTrack != null) previous.microphoneTrack.dispose();
            if (previous.microphoneSource != null) previous.microphoneSource.dispose();
        }
        video.clear();
        listener.steering(false);
        listener.motor(false);
        updateLights();
        updateAudio();
    }

    private void disconnect() {
        main.removeCallbacks(connectAgain);
        retryOnResume = false;
        cancelSessionRetry();
        WebSocket previous = socket;
        boolean wasOpen = socketOpen;
        // OkHttp queues close() until upgrade completes. A late upgrade could
        // reclaim the slot from a newer connection, so abort pending handshakes.
        if (previous != null && !wasOpen) previous.cancel();
        closeCall();
        profile = null;
        socket = null;
        socketOpen = false;
        if (previous != null && wasOpen) previous.close(1000, null);
    }

    void release() {
        disconnect();
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
        factory.dispose();
        audioDevice.release();
        video.release();
        egl.release();
    }

    private final class Call {
        final String id;
        final boolean direct;
        final PeerConnection.RTCConfiguration config;
        final long startedAt = SystemClock.elapsedRealtime();
        final List<IceCandidate> remoteCandidates = new ArrayList<>();
        final Runnable watchdog = () -> restart(this, true);
        final Runnable iceCheck = () -> checkInitialIce(this);
        final Runnable recoveryCheck = () -> checkInterruptedMedia(this);
        final Runnable iceDeadline = () -> sendAnswer(this);
        final Runnable headlightTimeout = () -> {
            headlightPending = false;
            if (call == this) updateLights();
        };
        final Runnable helpTimeout = () -> finishHelp(this, "小车暂未确认求助请求，请稍后重试。");
        PeerConnection peer;
        VideoTrack receivedVideo;
        RtpSender microphoneSender;
        AudioSource microphoneSource;
        AudioTrack microphoneTrack;
        String route;
        int interruption;
        long recoveryBytes;
        boolean answering, passiveDtls, relayOffer, remoteSet, localSet, graceScheduled, answerSent, connected, steering;
        boolean motor, lights, headlight, headlightPending, supportsHelp, helpPending;

        Call(String id, boolean direct, PeerConnection.RTCConfiguration config) {
            this.id = id;
            this.direct = direct;
            this.config = config;
        }
    }

    private class AnswerObserver implements SdpObserver {
        final Call active;
        AnswerObserver(Call active) { this.active = active; }
        @Override public void onCreateSuccess(SessionDescription description) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String error) { negotiationFailed(error); }
        @Override public void onSetFailure(String error) { negotiationFailed(error); }

        private void negotiationFailed(String error) {
            Log.w("P4Rtc", "SDP negotiation failed: " + error);
            main.post(() -> restart(active, true));
        }
    }

    private final class PeerEvents implements PeerConnection.Observer {
        final Call active;
        PeerEvents(Call active) { this.active = active; }
        @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
            main.post(() -> peerState(active, state));
        }
        @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) { main.post(() -> gather(active)); }
        @Override public void onIceCandidate(IceCandidate candidate) { main.post(() -> gather(active)); }
        @Override public void onTrack(RtpTransceiver transceiver) {
            MediaStreamTrack track = transceiver.getReceiver().track();
            main.post(() -> receiveVideo(active, track));
        }
        @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
        @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {}
        @Override public void onIceConnectionReceivingChange(boolean receiving) {}
        @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
        @Override public void onAddStream(MediaStream stream) {}
        @Override public void onRemoveStream(MediaStream stream) {}
        @Override public void onDataChannel(DataChannel channel) {}
        @Override public void onRenegotiationNeeded() {}
    }
}
