package com.freesic.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.LruCache;
import okhttp3.Headers;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import org.schabi.newpipe.extractor.Image;
import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.StreamingService;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;
import org.schabi.newpipe.extractor.localization.ContentCountry;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.search.SearchInfo;
import org.schabi.newpipe.extractor.services.youtube.ItagItem;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.AudioTrackType;
import org.schabi.newpipe.extractor.stream.ContentAvailability;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;
import org.schabi.newpipe.extractor.stream.StreamType;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;

public final class YouTubeAudio {
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int MAX_SEARCH_RESULTS = 20;
    private static final long MAX_ARTWORK_BYTES = 5L * 1024L * 1024L;
    private static final int THUMB_CACHE_BYTES = 8 * 1024 * 1024;
    private static final long CHUNK_SIZE = 256L * 1024L;
    private static final int SEGMENT_WORKERS = 3;
    private static final Object INIT_LOCK = new Object();
    private static volatile boolean initialized;

    private static final LruCache<String, Bitmap> THUMB_CACHE = new LruCache<>(THUMB_CACHE_BYTES) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getAllocationByteCount());
        }
    };

    private static final OkHttpClient HTTP = buildHttpClient();

    private static OkHttpClient buildHttpClient() {
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(32);
        dispatcher.setMaxRequestsPerHost(12);
        return new OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(new ConnectionPool(8, 2, TimeUnit.MINUTES))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build();
    }

    private YouTubeAudio() {}

    public static final class SearchResult {
        public final String url, title, uploader, thumbnailUrl;
        public final long durationSec;

        public SearchResult(String url, String title, String uploader, String thumbnailUrl, long durationSec) {
            this.url = url == null ? "" : url;
            this.title = title == null ? "" : title;
            this.uploader = uploader == null ? "" : uploader;
            this.thumbnailUrl = thumbnailUrl == null ? "" : thumbnailUrl;
            this.durationSec = Math.max(0, durationSec);
        }
    }

    public static final class AudioOption {
        public final String formatName, mimeType, extension, url, qualityLabel;
        public final int bitrateKbps;
        public final long approxBytes;

        public AudioOption(String formatName, String mimeType, String extension, String url,
                           String qualityLabel, int bitrateKbps, long approxBytes) {
            this.formatName = formatName;
            this.mimeType = mimeType;
            this.extension = extension;
            this.url = url;
            this.qualityLabel = qualityLabel;
            this.bitrateKbps = bitrateKbps;
            this.approxBytes = approxBytes;
        }
    }

    public static final class VideoInfo {
        public final String url, title, uploader, thumbnailUrl;
        public final long durationSec;
        public final List<AudioOption> audioOptions;

        public VideoInfo(String url, String title, String uploader, String thumbnailUrl,
                         long durationSec, List<AudioOption> audioOptions) {
            this.url = url == null ? "" : url;
            this.title = title == null ? "" : title;
            this.uploader = uploader == null ? "" : uploader;
            this.thumbnailUrl = thumbnailUrl == null ? "" : thumbnailUrl;
            this.durationSec = Math.max(0, durationSec);
            this.audioOptions = Collections.unmodifiableList(new ArrayList<>(audioOptions));
        }
    }

    public interface ProgressListener {
        void onProgress(long downloadedBytes, long totalBytes);
    }

    public interface CancelCheck {
        boolean isPaused();
        boolean isCancelled();
    }

    public static final class DownloadPausedException extends IOException {
        public DownloadPausedException() { super("Download pausado"); }
    }

    public static final class DownloadCancelledException extends IOException {
        public DownloadCancelledException() { super("Download cancelado"); }
    }

    public static boolean isYouTubeUrl(String input) {
        return MusicLogic.isYouTubeUrl(input);
    }

    public static Bitmap fetchThumbnailBitmap(String url, int maxSizePx) {
        if (url == null || url.trim().isEmpty()) return null;
        String cleanUrl = url.trim();
        int targetMax = Math.max(64, maxSizePx);
        String cacheKey = cleanUrl + "#" + targetMax;
        Bitmap cached = THUMB_CACHE.get(cacheKey);
        if (cached != null && !cached.isRecycled()) return cached;

        okhttp3.Request req = new okhttp3.Request.Builder()
                .url(cleanUrl)
                .header("User-Agent", USER_AGENT)
                .build();
        try (okhttp3.Response res = HTTP.newCall(req).execute()) {
            ResponseBody body = res.body();
            if (!res.isSuccessful() || body == null) return null;
            long len = body.contentLength();
            if (len > MAX_ARTWORK_BYTES) return null;

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            long total = 0L;
            try (InputStream in = body.byteStream()) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_ARTWORK_BYTES) return null;
                    out.write(buffer, 0, read);
                }
            }
            byte[] bytes = out.toByteArray();
            if (bytes.length == 0) return null;

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            int sampleSize = 1;
            while ((bounds.outWidth / (sampleSize * 2)) >= targetMax
                    || (bounds.outHeight / (sampleSize * 2)) >= targetMax) {
                sampleSize *= 2;
            }
            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inSampleSize = sampleSize;
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, decodeOpts);
            if (bitmap == null) return null;

            int maxDim = Math.max(bitmap.getWidth(), bitmap.getHeight());
            if (maxDim > targetMax) {
                int scaledW = Math.max(1, bitmap.getWidth() * targetMax / maxDim);
                int scaledH = Math.max(1, bitmap.getHeight() * targetMax / maxDim);
                Bitmap scaled = Bitmap.createScaledBitmap(bitmap, scaledW, scaledH, true);
                if (scaled != bitmap) bitmap.recycle();
                bitmap = scaled;
            }
            THUMB_CACHE.put(cacheKey, bitmap);
            return bitmap;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void ensureInit() {
        if (initialized) return;
        synchronized (INIT_LOCK) {
            if (initialized) return;
            NewPipe.init(new OkHttpDownloader(HTTP), new Localization("pt", "BR"), new ContentCountry("BR"));
            initialized = true;
        }
    }

    public static List<SearchResult> search(String query) throws IOException, ExtractionException {
        if (query == null || query.trim().isEmpty()) {
            throw new IllegalArgumentException("Digite um termo ou link do YouTube.");
        }
        ensureInit();
        StreamingService youtube = ServiceList.YouTube;
        SearchInfo info = SearchInfo.getInfo(youtube, youtube.getSearchQHFactory().fromQuery(query.trim()));
        List<SearchResult> results = new ArrayList<>();
        for (InfoItem item : info.getRelatedItems()) {
            if (!(item instanceof StreamInfoItem)) continue;
            StreamInfoItem stream = (StreamInfoItem) item;
            StreamType type = stream.getStreamType();
            if (type == StreamType.LIVE_STREAM || type == StreamType.AUDIO_LIVE_STREAM) continue;
            if (stream.getDuration() <= 0 || stream.getContentAvailability() == ContentAvailability.UPCOMING) continue;
            String url = stream.getUrl();
            if (url == null || url.trim().isEmpty()) continue;
            results.add(new SearchResult(
                    url,
                    nonEmpty(stream.getName(), "Sem título"),
                    nonEmpty(stream.getUploaderName(), "YouTube"),
                    bestThumbnail(stream.getThumbnails()),
                    stream.getDuration()
            ));
            if (results.size() >= MAX_SEARCH_RESULTS) break;
        }
        return Collections.unmodifiableList(results);
    }

    public static VideoInfo inspect(String videoUrl) throws IOException, ExtractionException {
        String normalized = MusicLogic.normalizeYouTubeUrl(videoUrl);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Link do YouTube inválido.");
        }
        ensureInit();
        StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube, normalized);
        StreamType type = info.getStreamType();
        if (type == StreamType.LIVE_STREAM || type == StreamType.AUDIO_LIVE_STREAM) {
            throw new IOException("Transmissões ao vivo não podem ser baixadas.");
        }
        ContentAvailability availability = info.getContentAvailability();
        if (availability == ContentAvailability.MEMBERSHIP
                || availability == ContentAvailability.PAID
                || availability == ContentAvailability.UPCOMING) {
            throw new IOException("Vídeo indisponível (exclusivo para membros, pago ou estreia).");
        }
        List<AudioStream> rawStreams = info.getAudioStreams();
        if (rawStreams == null || rawStreams.isEmpty()) {
            throw new IOException("Nenhuma faixa de áudio encontrada para este vídeo.");
        }
        boolean hasOriginal = false;
        for (AudioStream stream : rawStreams) {
            if (stream.getAudioTrackType() == AudioTrackType.ORIGINAL) {
                hasOriginal = true;
                break;
            }
        }
        long durationSec = Math.max(0, info.getDuration());
        Map<String, AudioOption> deduped = new LinkedHashMap<>();
        for (AudioStream stream : rawStreams) {
            if (!stream.isUrl() || stream.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP) continue;
            if (hasOriginal && stream.getAudioTrackType() != null
                    && stream.getAudioTrackType() != AudioTrackType.ORIGINAL) {
                continue;
            }
            String streamUrl = stream.getContent();
            if (streamUrl == null || streamUrl.trim().isEmpty()) continue;
            MediaFormat format = stream.getFormat();
            if (format == null) continue;

            FormatSpec spec = mapFormat(format);
            int bitrateKbps = resolveBitrateKbps(stream);
            ItagItem itag = stream.getItagItem();
            long contentLength = itag != null ? itag.getContentLength() : -1L;
            long approxBytes = contentLength > 0
                    ? contentLength
                    : (bitrateKbps > 0 && durationSec > 0 ? (long) bitrateKbps * 1000L * durationSec / 8L : -1L);

            String label = bitrateKbps > 0
                    ? spec.formatName + " · " + bitrateKbps + " kbps"
                    : spec.formatName;
            AudioOption candidate = new AudioOption(
                    spec.formatName, spec.mimeType, spec.extension, streamUrl, label, bitrateKbps, approxBytes);
            String key = spec.extension + ":" + bitrateKbps;
            AudioOption existing = deduped.get(key);
            if (existing == null || candidate.approxBytes > existing.approxBytes) {
                deduped.put(key, candidate);
            }
        }
        if (deduped.isEmpty()) {
            throw new IOException("Nenhuma faixa de áudio compatível encontrada (stream protegido por DRM ou indisponível).");
        }
        List<AudioOption> options = new ArrayList<>(deduped.values());
        options.sort(Comparator.comparingInt((AudioOption o) -> o.bitrateKbps).reversed()
                .thenComparingInt(o -> "m4a".equals(o.extension) ? 0 : 1));

        String canonicalUrl = nonEmpty(info.getUrl(), normalized);
        return new VideoInfo(
                canonicalUrl,
                nonEmpty(info.getName(), "Áudio do YouTube"),
                nonEmpty(info.getUploaderName(), "YouTube"),
                bestThumbnail(info.getThumbnails()),
                durationSec,
                options
        );
    }

    public static long[] savedProgress(Context context, VideoInfo info, AudioOption option) {
        if (context == null || info == null || option == null) return new long[]{0L, 0L};
        Context app = context.getApplicationContext();
        File partDir = new File(app.getFilesDir(), "yt-parts");
        String key = partialKey(info, option);
        File partFile = new File(partDir, key + ".part");
        File metaFile = new File(partDir, key + ".meta");
        if (!partFile.isFile() || !metaFile.isFile()) return new long[]{0L, 0L};
        PartialMeta meta = readMeta(metaFile);
        if (meta == null || meta.totalBytes <= 0 || partFile.length() != meta.totalBytes) {
            return new long[]{0L, 0L};
        }
        return new long[]{computeCompletedBytes(meta.done, meta.totalBytes, meta.chunkSize), meta.totalBytes};
    }

    public static void discardPartial(Context context, VideoInfo info, AudioOption option) {
        if (context == null || info == null || option == null) return;
        Context app = context.getApplicationContext();
        File partDir = new File(app.getFilesDir(), "yt-parts");
        String key = partialKey(info, option);
        deleteQuietly(new File(partDir, key + ".part"));
        deleteQuietly(new File(partDir, key + ".meta"));
    }

    public static Track download(Context context, VideoInfo info, AudioOption option, ProgressListener listener)
            throws IOException {
        return download(context, info, option, listener, null);
    }

    public static Track download(Context context, VideoInfo info, AudioOption option,
                                 ProgressListener listener, CancelCheck control)
            throws IOException {
        if (context == null || info == null || option == null || option.url == null || option.url.isEmpty()) {
            throw new IllegalArgumentException("Dados de download inválidos.");
        }
        Context app = context.getApplicationContext();
        String title = nonEmpty(info.title, "Áudio do YouTube");
        String artist = nonEmpty(info.uploader, "YouTube");
        String baseName = MusicLogic.sanitizeFilename(title);
        String ext = nonEmpty(option.extension, "m4a");
        String mime = nonEmpty(option.mimeType, "audio/mp4");

        File partDir = new File(app.getFilesDir(), "yt-parts");
        if (!partDir.exists() && !partDir.mkdirs()) {
            throw new IOException("Não foi possível preparar pasta temporária de download.");
        }
        String key = partialKey(info, option);
        File partFile = new File(partDir, key + ".part");
        File metaFile = new File(partDir, key + ".meta");

        downloadToPartialFile(info, option, partFile, metaFile, listener, control);

        String trackUri;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                trackUri = saveFileToMediaStore(app, partFile, title, artist, baseName, ext, mime,
                        info.durationSec);
            } else {
                trackUri = saveFileToLegacyPublic(app, partFile, baseName, ext, mime);
            }
        } finally {
            deleteQuietly(partFile);
            deleteQuietly(metaFile);
        }

        String artUri = downloadThumbnail(app, trackUri, info.thumbnailUrl);
        if (!artUri.isEmpty()) {
            new Store(app).prefs.edit().putString("art_override_" + trackUri, artUri).apply();
            Artwork.invalidate(trackUri);
        }

        long durationMs = info.durationSec > 0 ? info.durationSec * 1000L : probeDurationMs(app, trackUri);
        Track track = new Track(
                trackUri,
                title,
                artist,
                "YouTube",
                "Music/Freesic/",
                artUri,
                durationMs,
                System.currentTimeMillis() / 1000L,
                false
        );
        new Store(app).addImport(track);
        return track;
    }

    private static String saveFileToMediaStore(Context app, File sourceFile, String title, String artist,
                                               String baseName, String ext, String mime, long durationSec)
            throws IOException {
        ContentResolver resolver = app.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Audio.Media.DISPLAY_NAME, baseName + "." + ext);
        values.put(MediaStore.Audio.Media.MIME_TYPE, mime);
        values.put(MediaStore.Audio.Media.TITLE, title);
        values.put(MediaStore.Audio.Media.ARTIST, artist);
        values.put(MediaStore.Audio.Media.ALBUM, "YouTube");
        values.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Freesic");
        values.put(MediaStore.Audio.Media.IS_PENDING, 1);
        if (durationSec > 0) {
            values.put(MediaStore.Audio.Media.DURATION, durationSec * 1000L);
        }

        Uri itemUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
        if (itemUri == null) {
            throw new IOException("Não foi possível criar o arquivo na pasta Músicas.");
        }
        try {
            try (InputStream in = new FileInputStream(sourceFile);
                 OutputStream out = resolver.openOutputStream(itemUri)) {
                if (out == null) throw new IOException("Não foi possível gravar o arquivo de áudio.");
                copyStream(in, out);
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Audio.Media.IS_PENDING, 0);
            resolver.update(itemUri, ready, null, null);
            return itemUri.toString();
        } catch (IOException | RuntimeException e) {
            try { resolver.delete(itemUri, null, null); } catch (Exception ignored) {}
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Falha ao salvar áudio: " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("deprecation")
    private static String saveFileToLegacyPublic(Context app, File sourceFile, String baseName,
                                                 String ext, String mime) throws IOException {
        File musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC);
        File freesicDir = new File(musicDir, "Freesic");
        if (!freesicDir.exists() && !freesicDir.mkdirs()) {
            throw new IOException("Permita o armazenamento para salvar músicas em Music/Freesic.");
        }
        File target = uniqueFile(freesicDir, baseName, ext);
        try (InputStream in = new FileInputStream(sourceFile);
             OutputStream out = new FileOutputStream(target)) {
            copyStream(in, out);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(target);
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Falha ao salvar áudio: " + e.getMessage(), e);
        }

        Uri[] scanned = new Uri[1];
        CountDownLatch latch = new CountDownLatch(1);
        MediaScannerConnection.scanFile(
                app,
                new String[]{target.getAbsolutePath()},
                new String[]{mime},
                (path, uri) -> {
                    scanned[0] = uri;
                    latch.countDown();
                }
        );
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return scanned[0] != null ? scanned[0].toString() : Uri.fromFile(target).toString();
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[32768];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        out.flush();
    }

    private static void downloadToPartialFile(VideoInfo info, AudioOption option, File partFile, File metaFile,
                                              ProgressListener listener, CancelCheck control) throws IOException {
        checkControl(control);
        AtomicReference<String> activeUrl = new AtomicReference<>(option.url);
        Object refreshLock = new Object();

        PartialMeta existingMeta = (partFile.isFile() && metaFile.isFile()) ? readMeta(metaFile) : null;
        long total = (existingMeta != null && existingMeta.totalBytes > 0 && partFile.length() == existingMeta.totalBytes)
                ? existingMeta.totalBytes
                : probeTotalLength(activeUrl.get());

        if (total <= 0) {
            // Fallback for streams without Range/Content-Range support
            try {
                try (OutputStream out = new FileOutputStream(partFile)) {
                    streamSequential(activeUrl.get(), option.approxBytes, out, listener, control);
                }
                return;
            } catch (DownloadCancelledException e) {
                deleteQuietly(partFile);
                deleteQuietly(metaFile);
                throw e;
            }
        }

        long chunkSize = existingMeta != null && existingMeta.totalBytes == total && existingMeta.chunkSize > 0
                ? existingMeta.chunkSize
                : CHUNK_SIZE;
        int chunkCount = (int) ((total + chunkSize - 1) / chunkSize);
        char[] done;
        if (existingMeta != null && existingMeta.totalBytes == total
                && existingMeta.done != null && existingMeta.done.length == chunkCount
                && partFile.length() == total) {
            done = existingMeta.done;
        } else {
            done = new char[chunkCount];
            Arrays.fill(done, '0');
            try (RandomAccessFile initRaf = new RandomAccessFile(partFile, "rw")) {
                initRaf.setLength(total);
            }
            writeMeta(metaFile, total, chunkSize, done);
        }

        long initialBytes = computeCompletedBytes(done, total, chunkSize);
        AtomicLong completedBytes = new AtomicLong(initialBytes);
        if (listener != null) {
            listener.onProgress(initialBytes, total);
        }
        if (initialBytes >= total) return;

        int remainingChunks = 0;
        for (char c : done) if (c != '1') remainingChunks++;
        int workers = Math.max(1, Math.min(SEGMENT_WORKERS, remainingChunks));

        Object stateLock = new Object();
        boolean[] claimed = new boolean[chunkCount];
        for (int i = 0; i < chunkCount; i++) {
            if (done[i] == '1') claimed[i] = true;
        }

        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try (RandomAccessFile raf = new RandomAccessFile(partFile, "rw")) {
            Callable<Void> worker = () -> {
                while (true) {
                    checkControl(control);
                    int idx = -1;
                    synchronized (stateLock) {
                        for (int i = 0; i < chunkCount; i++) {
                            if (!claimed[i]) {
                                claimed[i] = true;
                                idx = i;
                                break;
                            }
                        }
                    }
                    if (idx < 0) return null;

                    long start = idx * chunkSize;
                    long end = Math.min(total - 1, start + chunkSize - 1);
                    int expectedLen = (int) (end - start + 1);
                    byte[] chunkData = fetchRangeChunk(info, option, activeUrl, refreshLock, start, end, expectedLen, control);

                    long nowCompleted;
                    synchronized (stateLock) {
                        raf.seek(start);
                        raf.write(chunkData);
                        if (done[idx] != '1') {
                            done[idx] = '1';
                            writeMeta(metaFile, total, chunkSize, done);
                            nowCompleted = completedBytes.addAndGet(chunkData.length);
                        } else {
                            nowCompleted = completedBytes.get();
                        }
                    }
                    if (listener != null) {
                        listener.onProgress(Math.min(total, nowCompleted), total);
                    }
                }
            };

            List<Future<Void>> futures = new ArrayList<>(workers);
            for (int w = 0; w < workers; w++) futures.add(pool.submit(worker));
            for (Future<Void> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    pool.shutdownNow();
                    Throwable cause = e.getCause();
                    if (cause instanceof DownloadCancelledException) {
                        deleteQuietly(partFile);
                        deleteQuietly(metaFile);
                        throw (DownloadCancelledException) cause;
                    }
                    if (cause instanceof DownloadPausedException) {
                        throw (DownloadPausedException) cause;
                    }
                    if (cause instanceof IOException) throw (IOException) cause;
                    throw new IOException("Falha no download segmentado: " + (cause != null ? cause.getMessage() : e.getMessage()), cause);
                } catch (InterruptedException e) {
                    pool.shutdownNow();
                    Thread.currentThread().interrupt();
                    throw new DownloadPausedException();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static byte[] fetchRangeChunk(VideoInfo info, AudioOption option, AtomicReference<String> activeUrl,
                                          Object refreshLock, long start, long end, int expectedLen,
                                          CancelCheck control) throws IOException {
        boolean refreshed = false;
        IOException lastError = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            checkControl(control);
            String currentUrl = activeUrl.get();
            okhttp3.Request req = new okhttp3.Request.Builder()
                    .url(currentUrl)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=" + start + "-" + end)
                    .build();
            Call call = HTTP.newCall(req);
            try (okhttp3.Response res = call.execute()) {
                if ((res.code() == 401 || res.code() == 403) && !refreshed) {
                    refreshed = true;
                    refreshStreamUrl(info, option, activeUrl, currentUrl, refreshLock);
                    continue;
                }
                if (res.code() != 206 && !(start == 0 && res.code() == 200 && res.body() != null && res.body().contentLength() == expectedLen)) {
                    throw new IOException("Erro ao baixar trecho (HTTP " + res.code() + ").");
                }
                ResponseBody body = res.body();
                if (body == null) {
                    throw new IOException("Resposta de áudio vazia.");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream(expectedLen);
                byte[] buf = new byte[16384];
                try (InputStream in = body.byteStream()) {
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        if (control != null) {
                            if (control.isCancelled()) {
                                call.cancel();
                                throw new DownloadCancelledException();
                            }
                            if (control.isPaused()) {
                                call.cancel();
                                throw new DownloadPausedException();
                            }
                        }
                        if (Thread.currentThread().isInterrupted()) {
                            call.cancel();
                            throw new DownloadPausedException();
                        }
                        out.write(buf, 0, read);
                    }
                }
                byte[] bytes = out.toByteArray();
                if (bytes.length != expectedLen && res.code() == 206) {
                    throw new IOException("Trecho incompleto (" + bytes.length + " de " + expectedLen + " bytes).");
                }
                return bytes;
            } catch (DownloadCancelledException | DownloadPausedException e) {
                throw e;
            } catch (IOException e) {
                lastError = e;
                checkControl(control);
            }
        }
        throw lastError != null ? lastError : new IOException("Falha ao baixar áudio.");
    }

    private static void refreshStreamUrl(VideoInfo info, AudioOption option, AtomicReference<String> activeUrl,
                                         String failedUrl, Object refreshLock) throws IOException {
        synchronized (refreshLock) {
            if (!failedUrl.equals(activeUrl.get())) return;
            try {
                VideoInfo fresh = inspect(info.url);
                for (AudioOption opt : fresh.audioOptions) {
                    if (opt.qualityLabel.equals(option.qualityLabel)) {
                        activeUrl.set(opt.url);
                        return;
                    }
                }
                for (AudioOption opt : fresh.audioOptions) {
                    if (opt.extension.equals(option.extension)) {
                        activeUrl.set(opt.url);
                        return;
                    }
                }
                if (!fresh.audioOptions.isEmpty()) {
                    activeUrl.set(fresh.audioOptions.get(0).url);
                    return;
                }
            } catch (ExtractionException e) {
                throw new IOException("Link expirado e não foi possível renovar: " + e.getMessage(), e);
            }
        }
    }

    private static long probeTotalLength(String url) {
        okhttp3.Request req = new okhttp3.Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=0-0")
                .build();
        try (okhttp3.Response res = HTTP.newCall(req).execute()) {
            String cr = res.header("Content-Range");
            if (cr != null) {
                int slash = cr.lastIndexOf('/');
                if (slash >= 0 && slash + 1 < cr.length()) {
                    String totalStr = cr.substring(slash + 1).trim();
                    if (!"*".equals(totalStr)) {
                        return Long.parseLong(totalStr);
                    }
                }
            }
        } catch (Exception ignored) {}
        return -1L;
    }

    private static void streamSequential(String url, long approxBytes, OutputStream out,
                                         ProgressListener listener, CancelCheck control) throws IOException {
        long downloaded = 0L;
        long total = approxBytes;
        int attempts = 0;

        while (attempts < 3) {
            checkControl(control);
            attempts++;
            okhttp3.Request.Builder req = new okhttp3.Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept-Encoding", "identity");
            if (downloaded > 0) {
                req.header("Range", "bytes=" + downloaded + "-");
            }
            Call call = HTTP.newCall(req.build());
            try (okhttp3.Response res = call.execute()) {
                if (downloaded > 0 && res.code() != 206) {
                    throw new IOException("Servidor não suportou retomada do download (HTTP " + res.code() + ").");
                }
                if (!res.isSuccessful()) {
                    throw new IOException("Erro ao baixar áudio (HTTP " + res.code() + ").");
                }
                ResponseBody body = res.body();
                if (body == null) {
                    throw new IOException("Resposta de áudio vazia.");
                }
                long contentLength = body.contentLength();
                if (downloaded == 0 && contentLength > 0) {
                    total = contentLength;
                } else if (downloaded > 0 && contentLength > 0 && total <= 0) {
                    total = downloaded + contentLength;
                }

                byte[] buffer = new byte[16384];
                try (InputStream in = body.byteStream()) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (control != null) {
                            if (control.isCancelled()) { call.cancel(); throw new DownloadCancelledException(); }
                            if (control.isPaused()) { call.cancel(); throw new DownloadPausedException(); }
                        }
                        if (Thread.currentThread().isInterrupted()) {
                            call.cancel();
                            throw new DownloadPausedException();
                        }
                        out.write(buffer, 0, read);
                        downloaded += read;
                        if (listener != null) {
                            listener.onProgress(downloaded, total);
                        }
                    }
                }
                out.flush();
                if (total <= 0 || downloaded >= total) {
                    if (listener != null) {
                        listener.onProgress(downloaded, total > 0 ? total : downloaded);
                    }
                    return;
                }
            } catch (DownloadCancelledException | DownloadPausedException e) {
                throw e;
            } catch (IOException e) {
                if (attempts >= 3 || downloaded == 0 || total <= 0) {
                    throw e;
                }
            }
        }
    }

    private static void checkControl(CancelCheck control) throws IOException {
        if (control != null) {
            if (control.isCancelled()) throw new DownloadCancelledException();
            if (control.isPaused()) throw new DownloadPausedException();
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new DownloadPausedException();
        }
    }

    private static String partialKey(VideoInfo info, AudioOption option) {
        return sha256Hex(nonEmpty(info.url, option.url) + "|" + nonEmpty(option.qualityLabel, option.extension));
    }

    private static long computeCompletedBytes(char[] done, long totalBytes, long chunkSize) {
        long sum = 0L;
        for (int i = 0; i < done.length; i++) {
            if (done[i] == '1') {
                long start = i * chunkSize;
                long end = Math.min(totalBytes, start + chunkSize);
                sum += Math.max(0L, end - start);
            }
        }
        return Math.min(totalBytes, sum);
    }

    private static final class PartialMeta {
        final long totalBytes, chunkSize;
        final char[] done;

        PartialMeta(long totalBytes, long chunkSize, char[] done) {
            this.totalBytes = totalBytes;
            this.chunkSize = chunkSize;
            this.done = done;
        }
    }

    private static PartialMeta readMeta(File metaFile) {
        try (InputStream in = new FileInputStream(metaFile);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            String raw = out.toString(StandardCharsets.UTF_8.name());
            long total = -1L, chunkSize = CHUNK_SIZE;
            char[] done = null;
            for (String line : raw.split("\\r?\\n")) {
                if (line.startsWith("total=")) total = Long.parseLong(line.substring(6).trim());
                else if (line.startsWith("chunkSize=")) chunkSize = Long.parseLong(line.substring(10).trim());
                else if (line.startsWith("done=")) done = line.substring(5).trim().toCharArray();
            }
            if (total > 0 && chunkSize > 0 && done != null) {
                return new PartialMeta(total, chunkSize, done);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static void writeMeta(File metaFile, long totalBytes, long chunkSize, char[] done) throws IOException {
        String content = "total=" + totalBytes + "\nchunkSize=" + chunkSize + "\ndone=" + new String(done) + "\n";
        try (FileOutputStream out = new FileOutputStream(metaFile)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private static String downloadThumbnail(Context app, String trackUri, String thumbnailUrl) {
        if (thumbnailUrl == null || thumbnailUrl.trim().isEmpty()) return "";
        okhttp3.Request req = new okhttp3.Request.Builder()
                .url(thumbnailUrl)
                .header("User-Agent", USER_AGENT)
                .build();
        try (okhttp3.Response res = HTTP.newCall(req).execute()) {
            if (!res.isSuccessful() || res.body() == null) return "";
            long len = res.body().contentLength();
            if (len > MAX_ARTWORK_BYTES) return "";
            File dir = new File(app.getFilesDir(), "youtube-art");
            if (!dir.exists() && !dir.mkdirs()) return "";
            File outFile = new File(dir, sha256Hex(trackUri) + ".jpg");
            long written = 0L;
            byte[] buffer = new byte[8192];
            try (InputStream in = res.body().byteStream(); OutputStream out = new FileOutputStream(outFile)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    written += read;
                    if (written > MAX_ARTWORK_BYTES) {
                        //noinspection ResultOfMethodCallIgnored
                        outFile.delete();
                        return "";
                    }
                    out.write(buffer, 0, read);
                }
            }
            if (written == 0) {
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
                return "";
            }
            return Uri.fromFile(outFile).toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static long probeDurationMs(Context app, String trackUri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(app, Uri.parse(trackUri));
            String raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return raw == null ? 0L : Math.max(0L, Long.parseLong(raw));
        } catch (Exception ignored) {
            return 0L;
        } finally {
            try { retriever.release(); } catch (Exception ignored) {}
        }
    }

    private static File uniqueFile(File dir, String baseName, String ext) {
        File candidate = new File(dir, baseName + "." + ext);
        int index = 1;
        while (candidate.exists()) {
            candidate = new File(dir, baseName + " (" + index++ + ")." + ext);
        }
        return candidate;
    }

    private static int resolveBitrateKbps(AudioStream stream) {
        int avg = stream.getAverageBitrate();
        if (avg > 0) return avg;
        ItagItem itag = stream.getItagItem();
        if (itag != null && itag.getAverageBitrate() > 0) return itag.getAverageBitrate();
        int raw = stream.getBitrate();
        if (raw <= 0) return 0;
        return raw >= 1000 ? Math.round(raw / 1000f) : raw;
    }

    private static FormatSpec mapFormat(MediaFormat format) {
        switch (format) {
            case M4A:
            case MPEG_4:
                return new FormatSpec("M4A", "audio/mp4", "m4a");
            case WEBMA_OPUS:
            case OPUS:
                return new FormatSpec("Opus", "audio/webm", "webm");
            case WEBMA:
            case WEBM:
                return new FormatSpec("WebM", "audio/webm", "webm");
            case MP3:
                return new FormatSpec("MP3", "audio/mpeg", "mp3");
            case OGG:
                return new FormatSpec("OGG", "audio/ogg", "ogg");
            default:
                return new FormatSpec(
                        nonEmpty(format.getName(), "Áudio"),
                        nonEmpty(format.getMimeType(), "audio/*"),
                        nonEmpty(format.getSuffix(), "m4a")
                );
        }
    }

    private static String bestThumbnail(List<Image> images) {
        if (images == null || images.isEmpty()) return "";
        String bestUrl = "";
        int bestWidth = -1;
        for (Image img : images) {
            if (img == null || img.getUrl() == null || img.getUrl().trim().isEmpty()) continue;
            int w = img.getWidth();
            if (bestUrl.isEmpty() || w > bestWidth) {
                bestUrl = img.getUrl().trim();
                bestWidth = w;
            }
        }
        return bestUrl;
    }

    private static String nonEmpty(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private static String sha256Hex(String input) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >>> 4) & 15, 16))
                        .append(Character.forDigit(b & 15, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return Long.toHexString(input.hashCode());
        }
    }

    private static final class FormatSpec {
        final String formatName, mimeType, extension;

        FormatSpec(String formatName, String mimeType, String extension) {
            this.formatName = formatName;
            this.mimeType = mimeType;
            this.extension = extension;
        }
    }

    private static final class OkHttpDownloader extends Downloader {
        private final OkHttpClient client;

        OkHttpDownloader(OkHttpClient client) {
            this.client = client;
        }

        @Override
        public Response execute(Request request) throws IOException, ReCaptchaException {
            okhttp3.Request.Builder builder = new okhttp3.Request.Builder().url(request.url());
            Headers.Builder headersBuilder = new Headers.Builder();
            boolean hasUserAgent = false;
            String contentType = null;

            Map<String, List<String>> reqHeaders = request.headers();
            if (reqHeaders != null) {
                for (Map.Entry<String, List<String>> entry : reqHeaders.entrySet()) {
                    String name = entry.getKey();
                    if (name == null || entry.getValue() == null) continue;
                    if ("User-Agent".equalsIgnoreCase(name)) hasUserAgent = true;
                    if ("Content-Type".equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                        contentType = entry.getValue().get(0);
                    }
                    for (String val : entry.getValue()) {
                        if (val != null) headersBuilder.add(name, val);
                    }
                }
            }
            if (!hasUserAgent) {
                headersBuilder.add("User-Agent", USER_AGENT);
            }
            builder.headers(headersBuilder.build());

            String method = request.httpMethod() == null ? "GET" : request.httpMethod().toUpperCase(Locale.ROOT);
            byte[] data = request.dataToSend();
            RequestBody body = null;
            if (data != null) {
                MediaType mediaType = contentType != null ? MediaType.parse(contentType) : null;
                body = RequestBody.create(data, mediaType);
            } else if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                MediaType mediaType = contentType != null ? MediaType.parse(contentType) : null;
                body = RequestBody.create(new byte[0], mediaType);
            }
            builder.method(method, body);

            try (okhttp3.Response response = client.newCall(builder.build()).execute()) {
                if (response.code() == 429) {
                    throw new ReCaptchaException("reCaptcha Challenge requested", request.url());
                }
                ResponseBody resBody = response.body();
                String bodyString = resBody != null ? resBody.string() : "";
                return new Response(
                        response.code(),
                        response.message(),
                        response.headers().toMultimap(),
                        bodyString,
                        response.request().url().toString()
                );
            }
        }
    }
}
