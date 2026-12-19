package com.yang.controller.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 离线语音模型下载管理（按需下载，不进安装包）。
 *
 * 选型（2026-12-19 核实，sherpa-onnx 官方模型）：
 * - SenseVoiceSmall INT8：准确率最高，中英日韩粤，
 *   model.int8.onnx 239,233,841 B + tokens.txt，
 *   非流式（说完出字，带标点 ITN）。
 * - Zipformer Small CTC 中文 INT8：流式边说边出字，
 *   model.int8.onnx 约 26.3 MB + tokens/bbpe，极速省空间。
 * 两者二选一下载即可，也可都下、随时切换/删除。
 *
 * 下载源：Hugging Face 上 sherpa-onnx 作者 csukuangfj 的
 * 仓库，固定 revision 逐文件下载（不用 tar.bz2，免解压
 * 依赖）。SenseVoice 两文件有官方 LFS SHA-256，下载后
 * 强制校验；Zipformer 上游未公布逐文件哈希，首次下载
 * 记录大小+SHA-256 到 manifest.json，之后每次校验都
 * 与清单比对。半成品只写 .part，校验通过才改名，
 * 永不冒充就绪模型。
 *
 * 存储：filesDir/voice_models/<id>/（应用私有目录，
 * 卸载即删）。下载前查可用空间（模型大小*1.15+50MB）。
 *
 * 推理引擎：模型文件本身不等于能识别，还需链接
 * sherpa-onnx 运行时（AAR/.so）。引擎接入点只有
 * {@link #RUNTIME_LINKED} 一处；未接入前语音入口如实
 * 提示并走系统 SpeechRecognizer 兜底，绝不假装离线。
 */
public final class VoiceModelManager {

    /** sherpa-onnx 推理运行时接入点（唯一一处）。 */
    public static final boolean RUNTIME_LINKED = false;

    public static final String ID_SENSEVOICE = "sensevoice";
    public static final String ID_ZIPFORMER = "zipformer";
    public static final String[] IDS = {ID_SENSEVOICE, ID_ZIPFORMER};

    public interface Listener {
        /** 主线程回调：状态文案或进度变化。 */
        void onModelChanged(String id);
    }

    static final class FileSpec {
        final String name;
        final String url;
        final long exactBytes; // 0 = 上游只给约数
        final String sha256;   // null = 首次下载记录
        final long minBytes;

        FileSpec(String name, String url, long exactBytes,
                 String sha256, long minBytes) {
            this.name = name;
            this.url = url;
            this.exactBytes = exactBytes;
            this.sha256 = sha256;
            this.minBytes = minBytes;
        }
    }

    static final class Spec {
        final String id;
        final String title;
        final String tagline;
        final long approxBytes;
        final FileSpec[] files;

        Spec(String id, String title, String tagline,
             long approxBytes, FileSpec[] files) {
            this.id = id;
            this.title = title;
            this.tagline = tagline;
            this.approxBytes = approxBytes;
            this.files = files;
        }
    }

    private static final Spec SENSEVOICE = new Spec(
            ID_SENSEVOICE, "SenseVoice 高质量",
            "约230MB·准确率最高·中英日韩粤·说完出字带标点",
            239_549_735L,
            new FileSpec[]{
                    new FileSpec("model.int8.onnx",
                            "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/model.int8.onnx",
                            239_233_841L,
                            "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
                            200_000_000L),
                    new FileSpec("tokens.txt",
                            "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/tokens.txt",
                            315_894L,
                            "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
                            100_000L),
            });

    private static final Spec ZIPFORMER = new Spec(
            ID_ZIPFORMER, "Zipformer 极速",
            "约27MB·流式边说边出字·纯中文·省空间",
            26_800_000L,
            new FileSpec[]{
                    new FileSpec("model.int8.onnx",
                            "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/resolve/a5f60fe00dcfbaf68fcc1c6b5cf53061e144d6da/model.int8.onnx",
                            0, null, 20_000_000L),
                    new FileSpec("tokens.txt",
                            "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/resolve/a5f60fe00dcfbaf68fcc1c6b5cf53061e144d6da/tokens.txt",
                            0, null, 5_000L),
                    new FileSpec("bbpe.model",
                            "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/resolve/a5f60fe00dcfbaf68fcc1c6b5cf53061e144d6da/bbpe.model",
                            0, null, 100_000L),
            });

    public static Spec spec(String id) {
        return ID_ZIPFORMER.equals(id) ? ZIPFORMER : SENSEVOICE;
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;

    // 下载/校验状态（单任务串行，避免两个大文件抢带宽）。
    private String busyId = "";
    private int busyPercent = -1;
    private String busyLabel = "";
    private volatile boolean cancelRequested;
    private String lastMessage = "";

    public VoiceModelManager(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = context.getSharedPreferences(
                "yang_ime", Context.MODE_PRIVATE);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    // ------------------------------------------------------------ 路径/存储

    public File dir(String id) {
        return new File(new File(context.getFilesDir(),
                "voice_models"), id);
    }

    public long usedBytes(String id) {
        long total = 0;
        for (FileSpec file : spec(id).files) {
            File f = new File(dir(id), file.name);
            if (f.exists()) total += f.length();
        }
        return total;
    }

    public long freeBytes() {
        try {
            StatFs stat = new StatFs(
                    context.getFilesDir().getAbsolutePath());
            return stat.getAvailableBytes();
        } catch (Throwable e) {
            return 0;
        }
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.0f KB",
                    bytes / 1024.0);
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.ROOT, "%.0f MB",
                    bytes / 1048576.0);
        }
        return String.format(Locale.ROOT, "%.2f GB",
                bytes / 1073741824.0);
    }

    // ------------------------------------------------------------ 选择/状态

    public String selectedId() {
        String id = prefs.getString("voice_model", ID_SENSEVOICE);
        return ID_ZIPFORMER.equals(id) ? ID_ZIPFORMER : ID_SENSEVOICE;
    }

    public void select(String id) {
        prefs.edit().putString("voice_model", id).apply();
        lastMessage = isReady(id)
                ? "已切换到" + spec(id).title
                : "已选" + spec(id).title
                        + "，下载完成后生效；现在用系统语音";
        notifyChanged(id);
    }

    /** 文件齐全 + 大小与清单/官方值一致才算就绪。 */
    public boolean isReady(String id) {
        JSONObject manifest = loadManifest(id);
        if (manifest == null) return false;
        for (FileSpec file : spec(id).files) {
            File f = new File(dir(id), file.name);
            JSONObject entry = manifest.optJSONObject(file.name);
            if (entry == null || !f.exists()
                    || f.length() < file.minBytes
                    || f.length() != entry.optLong("bytes", -1)) {
                return false;
            }
            if (file.exactBytes > 0
                    && f.length() != file.exactBytes) {
                return false;
            }
        }
        return true;
    }

    public boolean isBusy(String id) {
        return id.equals(busyId);
    }

    public String stateText(String id) {
        if (isBusy(id)) {
            return busyLabel + (busyPercent >= 0
                    ? " " + busyPercent + "%" : "");
        }
        if (isReady(id)) {
            return "已就绪·" + formatBytes(usedBytes(id));
        }
        return "未下载";
    }

    public String lastMessage() {
        return lastMessage;
    }

    /** 语音入口当前实际走哪条路，如实给用户看。 */
    public String engineDescription() {
        String id = selectedId();
        if (isReady(id)) {
            return RUNTIME_LINKED
                    ? "离线语音·" + spec(id).title
                    : spec(id).title
                            + "模型已就绪·推理引擎待接入，暂用系统语音";
        }
        return "未下载离线模型·系统语音兜底";
    }

    private JSONObject loadManifest(String id) {
        try {
            File f = new File(dir(id), "manifest.json");
            if (!f.exists()) return null;
            byte[] data = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) {
                int read = 0;
                while (read < data.length) {
                    int n = in.read(data, read, data.length - read);
                    if (n < 0) break;
                    read += n;
                }
            }
            return new JSONObject(new String(data, "UTF-8"))
                    .optJSONObject("files");
        } catch (Throwable e) {
            return null;
        }
    }

    // ------------------------------------------------------------ 下载

    public void download(String id) {
        if (!busyId.isEmpty()) {
            lastMessage = "已有任务进行中，请等它完成";
            notifyChanged(id);
            return;
        }
        Spec spec = spec(id);
        // 存储校验：留 15% + 50MB 余量，不够不开始。
        long needed = (long) (spec.approxBytes * 1.15) + 50_000_000L;
        long free = freeBytes();
        if (free <= needed) {
            lastMessage = "空间不足：需要约" + formatBytes(needed)
                    + "，可用" + formatBytes(free);
            notifyChanged(id);
            return;
        }
        busyId = id;
        busyLabel = "下载中";
        busyPercent = 0;
        cancelRequested = false;
        lastMessage = "正在下载" + spec.title + "，建议连Wi-Fi";
        notifyChanged(id);
        new Thread(() -> performDownload(id),
                "voice-model-download").start();
    }

    public void cancel() {
        cancelRequested = true;
    }

    private void performDownload(String id) {
        Spec spec = spec(id);
        File dir = dir(id);
        String error = null;
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IllegalStateException("无法创建模型目录");
            }
            JSONObject files = new JSONObject();
            long doneBytes = 0;
            for (FileSpec file : spec.files) {
                File part = new File(dir, file.name + ".part");
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                downloadFile(file.url, part, doneBytes,
                        spec.approxBytes);
                setBusy("校验中", -1, id);
                long size = part.length();
                if (size < file.minBytes) {
                    throw new IllegalStateException(file.name
                            + "大小异常（" + formatBytes(size)
                            + "），已丢弃，请重试");
                }
                if (file.exactBytes > 0 && size != file.exactBytes) {
                    throw new IllegalStateException(file.name
                            + "大小与官方不一致，已丢弃，请重试");
                }
                String hash = sha256(part);
                if (file.sha256 != null
                        && !file.sha256.equals(hash)) {
                    throw new IllegalStateException(file.name
                            + "校验失败（SHA-256不符），已丢弃，请重试");
                }
                File dest = new File(dir, file.name);
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
                if (!part.renameTo(dest)) {
                    throw new IllegalStateException(
                            file.name + "落盘失败，请重试");
                }
                JSONObject entry = new JSONObject();
                entry.put("bytes", size);
                entry.put("sha256", hash);
                files.put(file.name, entry);
                doneBytes += size;
            }
            JSONObject manifest = new JSONObject();
            manifest.put("model", id);
            manifest.put("files", files);
            manifest.put("downloadedAt",
                    System.currentTimeMillis());
            File tmp = new File(dir, "manifest.json.part");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(manifest.toString().getBytes("UTF-8"));
            }
            File dest = new File(dir, "manifest.json");
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(dest);
        } catch (Throwable e) {
            error = cancelRequested
                    ? "已取消下载"
                    : (e.getMessage() != null && !e.getMessage().isEmpty()
                            ? e.getMessage()
                            : "下载失败，请检查网络后重试");
            cleanupParts(id);
        }
        final String result = error;
        main.post(() -> {
            busyId = "";
            busyPercent = -1;
            busyLabel = "";
            if (result == null) {
                prefs.edit().putString("voice_model", id).apply();
                lastMessage = spec.title + "下载完成并校验通过";
            } else {
                lastMessage = result;
            }
            notifyChanged(id);
        });
    }

    private void downloadFile(String urlText, File part,
                              long baseBytes, long totalBytes)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(urlText).openConnection();
        conn.setConnectTimeout(30_000);
        conn.setReadTimeout(60_000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "YANG-IME");
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException(
                        "服务器返回" + code + "，请稍后重试");
            }
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                long written = 0;
                int lastPercent = -1;
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    if (cancelRequested) {
                        throw new IllegalStateException("已取消");
                    }
                    out.write(buffer, 0, n);
                    written += n;
                    int percent = (int) Math.min(99,
                            (baseBytes + written) * 100
                                    / Math.max(totalBytes, 1));
                    if (percent != lastPercent) {
                        lastPercent = percent;
                        String id = busyId;
                        setBusy("下载中", percent, id);
                    }
                }
                out.flush();
            }
        } finally {
            conn.disconnect();
        }
    }

    private void cleanupParts(String id) {
        for (FileSpec file : spec(id).files) {
            //noinspection ResultOfMethodCallIgnored
            new File(dir(id), file.name + ".part").delete();
        }
        //noinspection ResultOfMethodCallIgnored
        new File(dir(id), "manifest.json.part").delete();
    }

    // ------------------------------------------------------------ 校验/删除

    /** 重新哈希全部文件，与官方值/清单比对。 */
    public void verify(String id) {
        if (!busyId.isEmpty()) {
            lastMessage = "已有任务进行中，请等它完成";
            notifyChanged(id);
            return;
        }
        busyId = id;
        busyLabel = "校验中";
        busyPercent = -1;
        lastMessage = "正在校验" + spec(id).title + "…";
        notifyChanged(id);
        new Thread(() -> {
            String error = null;
            try {
                JSONObject manifest = loadManifest(id);
                if (manifest == null) {
                    throw new IllegalStateException(
                            "没有下载清单，请重新下载");
                }
                for (FileSpec file : spec(id).files) {
                    File f = new File(dir(id), file.name);
                    JSONObject entry =
                            manifest.optJSONObject(file.name);
                    if (entry == null || !f.exists()
                            || f.length() != entry.optLong("bytes", -1)
                            || f.length() < file.minBytes) {
                        throw new IllegalStateException(file.name
                                + "缺失或大小不对，请重新下载");
                    }
                    String hash = sha256(f);
                    if (!hash.equals(entry.optString("sha256"))
                            || (file.sha256 != null
                                    && !file.sha256.equals(hash))) {
                        throw new IllegalStateException(file.name
                                + "已损坏（SHA-256不符），请删除后重新下载");
                    }
                }
            } catch (Throwable e) {
                error = e.getMessage() != null
                        ? e.getMessage() : "校验失败";
            }
            final String result = error;
            main.post(() -> {
                busyId = "";
                busyLabel = "";
                lastMessage = result == null
                        ? spec(id).title + "校验通过" : result;
                notifyChanged(id);
            });
        }, "voice-model-verify").start();
    }

    public void delete(String id) {
        if (isBusy(id)) {
            lastMessage = "正在下载/校验，先取消再删除";
            notifyChanged(id);
            return;
        }
        File dir = dir(id);
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                //noinspection ResultOfMethodCallIgnored
                child.delete();
            }
        }
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
        lastMessage = "已删除" + spec(id).title + "，空间已释放";
        notifyChanged(id);
    }

    // ------------------------------------------------------------ 工具

    /** 分块哈希，239MB 文件不整块进内存。 */
    static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, n);
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            hex.append(String.format(Locale.ROOT, "%02x", b));
        }
        return hex.toString();
    }

    private void setBusy(String label, int percent, String id) {
        main.post(() -> {
            busyLabel = label;
            busyPercent = percent;
            notifyChanged(id);
        });
    }

    private void notifyChanged(String id) {
        Listener current = listener;
        if (current != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                current.onModelChanged(id);
            } else {
                main.post(() -> current.onModelChanged(id));
            }
        }
    }
}
