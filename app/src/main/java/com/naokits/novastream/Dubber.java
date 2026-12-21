package com.naokits.novastream;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Sous-titres français générés par IA pour les films et séries sans VF. Tout le film est préparé en continu,
 * morceau de 3 minutes par morceau de 3 minutes, à partir de l'endroit regardé jusqu'à la fin puis le début :
 * le son est extrait, transcrit par Whisper et traduit en français. Chaque réplique s'affiche pendant qu'elle est
 * dite. Les traductions sont gardées en cache : revoir un film ne coûte rien.
 */
final class Dubber {

    interface Listener {
        /**
         * Avancement de la préparation. film = pourcentage du film prêt (-1 : rien à afficher).
         * passage = pourcentage du passage en cours quand la lecture attend (-1 : la lecture n'attend pas).
         */
        void onProgress(int film, int passage);
        /** Erreur définitive : les sous-titres s'arrêtent. */
        void onFatal(String message);
        /** Information à afficher quelques secondes. */
        void onInfo(String message);
    }

    private static final long CHUNK_MS = 180_000;
    private static final int RATE = 16_000;

    private final Context ctx;
    private final ExoPlayer player;
    private final TextView subtitleView;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final TreeMap<Long, String[]> lines = new TreeMap<>();  // début (ms) → {fin (ms), texte}
    private final Set<Long> ready = new HashSet<>();
    private volatile boolean active;
    private volatile long position;
    private volatile long duration;
    private String url;
    private String audioLang;
    private boolean waiting;
    private boolean announcedAll;
    private Thread worker;
    private final List<Thread> helpers = new ArrayList<>();
    /** Numéro de la séance : les fils d'une séance arrêtée s'arrêtent d'eux-mêmes. */
    private volatile int session;
    /** Morceaux dont le son est extrait et en cours de traduction. */
    private final Set<Long> pending = new HashSet<>();
    /** Vrai une fois tout le film prêt : la lecture a démarré et ne s'arrête plus pour les sous-titres. */
    private volatile boolean released;
    /** Morceaux où l'IA a entendu du français / une autre langue. */
    private volatile int frenchChunks, otherChunks;
    /** Vrai si les sous-titres ont été demandés automatiquement (réglage « sur tous les films »). */
    private boolean automatic;
    /** Morceau en préparation et son avancement (0 à 1). */
    private volatile long working = -1;
    private volatile double workProgress;

    private final Runnable tick = this::tick;

    Dubber(Context ctx, ExoPlayer player, TextView subtitleView, Listener listener) {
        this.ctx = ctx;
        this.player = player;
        this.subtitleView = subtitleView;
        this.listener = listener;
    }

    boolean isActive() {
        return active;
    }

    /** Vrai tant que le film entier se prépare avant de démarrer. */
    boolean preparingWholeFilm() {
        return active && !released;
    }

    /**
     * Démarre les sous-titres français pour l'adresse en cours de lecture. Tout le film est préparé d'abord (la
     * lecture attend, avec le cercle), puis il se lit sans interruption. automatic : demandé par le réglage
     * « sur tous les films » ; un film qui s'avère déjà en français démarre alors tout de suite, sans sous-titres.
     */
    void start(String url, String audioLang, boolean automatic) {
        stop();
        if (!AiKeys.any(ctx)) {
            listener.onFatal("Aucune clé IA : ajoutez-en une dans Paramètres › Sous-titres français (IA).");
            return;
        }
        this.automatic = automatic;
        released = false;
        frenchChunks = 0;
        otherChunks = 0;
        session++;
        this.url = url;
        this.audioLang = audioLang;
        synchronized (lines) {
            lines.clear();
            ready.clear();
            pending.clear();
        }
        active = true;
        announcedAll = false;
        working = -1;
        workProgress = 0;
        position = player.getCurrentPosition();
        duration = player.getDuration();
        worker = new Thread(this::work, "sous-titres-fr");
        worker.start();
        main.post(tick);
    }

    void stop() {
        active = false;
        main.removeCallbacks(tick);
        if (worker != null) worker.interrupt();
        worker = null;
        for (Thread t : helpers) t.interrupt();
        helpers.clear();
        subtitleView.setVisibility(View.GONE);
        if (waiting && player != null) player.play();
        waiting = false;
        listener.onProgress(-1, -1);
    }

    void release() {
        stop();
    }

    // ---------------------------------------------------------------- Affichage

    private long chunkCount() {
        return duration > 0 ? (duration + CHUNK_MS - 1) / CHUNK_MS : 0;
    }

    private void tick() {
        if (!active) return;
        long pos = player.getCurrentPosition();
        position = pos;
        if (duration <= 0) duration = player.getDuration();

        long chunk = pos / CHUNK_MS;
        boolean chunkReady;
        int readyCount;
        synchronized (lines) {
            chunkReady = ready.contains(chunk);
            readyCount = ready.size();
        }
        long total = chunkCount();
        double done = readyCount + (working >= 0 ? workProgress : 0);
        int film = total > 0 ? (int) Math.min(100, Math.floor(done * 100 / total)) : -1;
        if (total > 0 && readyCount >= total) {
            film = -1;
            if (!announcedAll) {
                announcedAll = true;
                int count;
                synchronized (lines) {
                    count = lines.size();
                }
                listener.onInfo(count == 0
                        ? "Aucune réplique trouvée : l'IA n'a entendu aucun dialogue dans ce film."
                        : "Sous-titres français prêts : " + count + " répliques" + stats() + ".");
            }
        }

        if (!released) {
            // Tout le film d'abord : la lecture attend que chaque morceau soit prêt.
            // Durée inconnue (flux sans fin connue) : on revient au passage par passage.
            if (total <= 0 || readyCount >= total) {
                released = true;
                chunkReady = chunkReady || total > 0;
            } else {
                chunkReady = false;
            }
        }
        if (!chunkReady) {
            if (player.isPlaying()) {
                player.pause();
                waiting = true;
            }
            int passage = !released ? Math.max(film, 0)
                    : working == chunk ? (int) Math.floor(workProgress * 100) : 0;
            listener.onProgress(Math.max(film, 0), passage);
        } else {
            if (waiting) {
                waiting = false;
                player.play();
            }
            listener.onProgress(film, -1);
        }
        showLine(pos);
        main.postDelayed(tick, 200);
    }

    /** Affiche la réplique traduite exactement pendant qu'elle est prononcée dans le film. */
    private void showLine(long pos) {
        String text = null;
        synchronized (lines) {
            Map.Entry<Long, String[]> cur = lines.floorEntry(pos);
            if (cur != null && pos <= Long.parseLong(cur.getValue()[0]) + 400) text = cur.getValue()[1];
        }
        if (text == null) {
            if (subtitleView.getVisibility() != View.GONE) subtitleView.setVisibility(View.GONE);
            return;
        }
        if (!text.contentEquals(subtitleView.getText())) subtitleView.setText(text);
        if (subtitleView.getVisibility() != View.VISIBLE) subtitleView.setVisibility(View.VISIBLE);
    }

    // ---------------------------------------------------------------- Préparation de tout le film

    /** Prochain morceau à préparer : celui regardé, puis les suivants jusqu'à la fin, puis ceux d'avant. */
    private long nextChunk() {
        long total = chunkCount();
        long current = position / CHUNK_MS;
        synchronized (lines) {
            if (total <= 0) return ready.contains(current) || pending.contains(current) ? -1 : current;
            for (long i = 0; i < total; i++) {
                long c = (current + i) % total;
                if (!ready.contains(c) && !pending.contains(c)) return c;
            }
        }
        return -1;
    }

    private boolean alive(int mine) {
        return active && mine == session;
    }

    /**
     * Un seul fil lit le son du film, morceau après morceau (une seule connexion au serveur IPTV), et plusieurs
     * fils l'envoient à l'IA en même temps : la traduction suit le rythme de l'extraction.
     */
    private void work() {
        final int mine = session;
        // Morceaux déjà traduits lors d'une séance précédente.
        long known = 0;
        while (alive(mine) && duration <= 0 && known++ < 50) sleep(200);
        for (long c = 0; alive(mine) && c < Math.max(chunkCount(), 1); c++) {
            try {
                File cache = cacheFile(c);
                if (cache.exists()) load(c, new JSONArray(readText(cache)));
            } catch (Exception ignored) {
                // Cache illisible : le morceau sera refait.
            }
        }
        final java.util.concurrent.LinkedBlockingQueue<Object[]> queue = new java.util.concurrent.LinkedBlockingQueue<>(3);
        synchronized (helpers) {
            for (int i = 0; i < 3; i++) {
                Thread t = new Thread(() -> translateLoop(mine, queue), "sous-titres-ia-" + i);
                helpers.add(t);
                t.start();
            }
        }
        int failures = 0;
        while (alive(mine)) {
            long todo = nextChunk();
            if (todo < 0) {
                sleep(1000);
                continue;
            }
            try {
                working = todo;
                workProgress = 0;
                byte[] wav = extractWav(todo * CHUNK_MS * 1000, (todo + 1) * CHUNK_MS * 1000);
                failures = 0;
                if (wav == null) {
                    // Après la fin réelle du film : rien à dire.
                    writeText(cacheFile(todo), "[]");
                    load(todo, new JSONArray());
                    continue;
                }
                synchronized (lines) {
                    pending.add(todo);
                }
                while (alive(mine) && !queue.offer(new Object[]{todo, wav}, 500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    // Les fils de l'IA sont occupés : on attend une place.
                }
            } catch (FatalException e) {
                fail(e.getMessage());
                return;
            } catch (SwitchException e) {
                // L'utilisateur a sauté ailleurs dans le film : on prépare d'abord ce passage-là.
            } catch (Exception e) {
                if (!alive(mine)) return;
                if (++failures >= 4) {
                    fail("La lecture du son a échoué : " + e.getMessage());
                    return;
                }
                sleep(3000);
            } finally {
                working = -1;
            }
        }
    }

    /** Fil de l'IA : prend un morceau extrait, le fait sous-titrer, le garde en cache. */
    private void translateLoop(int mine, java.util.concurrent.LinkedBlockingQueue<Object[]> queue) {
        while (alive(mine)) {
            Object[] job;
            try {
                job = queue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (job == null) continue;
            long chunk = (Long) job[0];
            byte[] wav = (byte[]) job[1];
            int failures = 0;
            while (alive(mine)) {
                try {
                    JSONArray result = subtitles(wav, chunk * CHUNK_MS);
                    if (!alive(mine)) return;
                    writeText(cacheFile(chunk), result.toString());
                    load(chunk, result);
                    break;
                } catch (FatalException e) {
                    if (alive(mine)) fail(e.getMessage());
                    return;
                } catch (Exception e) {
                    if (!alive(mine)) return;
                    if (++failures >= 4) {
                        fail("La traduction a échoué : " + e.getMessage());
                        return;
                    }
                    sleep(4000L * failures);
                }
            }
            synchronized (lines) {
                pending.remove(chunk);
            }
            checkFrench(mine);
        }
    }

    /**
     * Réglage automatique : si l'IA entend du français sur les premiers morceaux, le film n'a pas besoin de
     * sous-titres. On arrête et la lecture démarre tout de suite.
     */
    private void checkFrench(int mine) {
        if (!automatic || released || !alive(mine)) return;
        if (frenchChunks >= 2 && frenchChunks > otherChunks * 3) {
            main.post(() -> {
                if (!alive(mine)) return;
                stop();
                listener.onInfo("Ce film est en français : pas besoin de sous-titres, la lecture démarre.");
            });
        }
    }

    private void load(long chunk, JSONArray result) throws JSONException {
        synchronized (lines) {
            for (int i = 0; i < result.length(); i++) {
                JSONObject o = result.getJSONObject(i);
                lines.put(o.getLong("s"), new String[]{String.valueOf(o.getLong("e")), o.getString("t")});
            }
            ready.add(chunk);
        }
    }

    /** Vrai quand la lecture attend un autre passage que celui en préparation. */
    private boolean needsOtherChunk() {
        long wanted = position / CHUNK_MS;
        if (wanted == working) return false;
        synchronized (lines) {
            return !ready.contains(wanted) && !pending.contains(wanted);
        }
    }

    private static final class SwitchException extends Exception {
    }

    private void fail(String message) {
        main.post(() -> {
            stop();
            listener.onFatal(message);
        });
    }

    /** Son du morceau [début, fin[ en WAV mono 16 kHz (null après la fin du film). */
    private byte[] extractWav(long startUs, long endUs) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        try {
            try {
                if (url.startsWith("file:")) {
                    ex.setDataSource(Uri.parse(url).getPath());
                } else {
                    Map<String, String> headers = new HashMap<>();
                    headers.put("User-Agent", UserAgents.current(ctx));
                    ex.setDataSource(url, headers);
                }
            } catch (IOException e) {
                throw new FatalException("Le son du film ne peut pas être lu en parallèle de la vidéo (votre abonnement "
                        + "n'autorise peut-être qu'une connexion). Téléchargez le film, puis activez les sous-titres français.");
            }
            int track = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("audio/")) continue;
                if (track < 0) track = i;
                String lang = f.containsKey(MediaFormat.KEY_LANGUAGE) ? f.getString(MediaFormat.KEY_LANGUAGE) : null;
                if (audioLang != null && lang != null && lang.toLowerCase(Locale.ROOT).startsWith(audioLang)) {
                    track = i;
                    break;
                }
            }
            if (track < 0) throw new FatalException("Ce film n'a pas de piste son lisible.");
            ex.selectTrack(track);
            MediaFormat format = ex.getTrackFormat(track);
            // Certains fichiers (MPEG-TS, MP4 avec décalage) ne commencent pas à 0 : le lecteur, lui, part de 0.
            // Sans cette correction toutes les répliques arrivent en retard (ou en avance) du même écart.
            ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            long base = Math.max(0, ex.getSampleTime());
            startUs += base;
            endUs += base;
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            try {
                dec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
                dec.configure(format, null, null, 0);
            } catch (IOException | RuntimeException e) {
                throw new FatalException("Le format du son de ce film (" + format.getString(MediaFormat.KEY_MIME)
                        + ") n'est pas décodable sur cet appareil.");
            }
            dec.start();

            Downmixer mix = new Downmixer(format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            while (active) {
                if (!inputDone) {
                    int in = dec.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer buf = dec.getInputBuffer(in);
                        int size = buf == null ? -1 : ex.readSampleData(buf, 0);
                        long t = ex.getSampleTime();
                        if (size < 0 || t > endUs) {
                            dec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            dec.queueInputBuffer(in, 0, size, t, 0);
                            ex.advance();
                        }
                    }
                }
                int out = dec.dequeueOutputBuffer(info, 10_000);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = dec.getOutputFormat();
                    boolean isFloat = Build.VERSION.SDK_INT >= 24 && f.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT;
                    mix.reset(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), isFloat);
                } else if (out >= 0) {
                    ByteBuffer buf = dec.getOutputBuffer(out);
                    if (needsOtherChunk()) {
                        dec.releaseOutputBuffer(out, false);
                        throw new SwitchException();
                    }
                    if (info.presentationTimeUs > startUs) {
                        workProgress = Math.min(0.6, 0.6 * (info.presentationTimeUs - startUs) / (double) (endUs - startUs));
                    }
                    if (buf != null && info.size > 0 && info.presentationTimeUs >= startUs && info.presentationTimeUs < endUs) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        mix.add(buf.slice().order(ByteOrder.LITTLE_ENDIAN));
                    }
                    dec.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            byte[] pcm = mix.bytes();
            return pcm.length < RATE * 2 ? null : wav(pcm);
        } finally {
            if (dec != null) {
                try {
                    dec.stop();
                } catch (RuntimeException ignored) {
                    // Décodeur jamais démarré.
                }
                dec.release();
            }
            ex.release();
        }
    }

    /** Mélange en mono et ramène à 16 kHz (moyenne des échantillons de chaque intervalle). */
    private static final class Downmixer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int channels;
        private boolean isFloat;
        private double step;
        private double next;
        private double count;
        private double acc;
        private int accN;

        Downmixer(int rate, int channels) {
            reset(rate, channels, false);
        }

        void reset(int rate, int channels, boolean isFloat) {
            this.channels = Math.max(1, channels);
            this.isFloat = isFloat;
            step = rate / (double) RATE;
            next = step;
            count = 0;
        }

        void add(ByteBuffer b) {
            int frameBytes = channels * (isFloat ? 4 : 2);
            while (b.remaining() >= frameBytes) {
                double sum = 0;
                for (int c = 0; c < channels; c++) sum += isFloat ? b.getFloat() * 32767.0 : b.getShort();
                acc += sum / channels;
                accN++;
                count += 1;
                if (count >= next) {
                    int v = (int) Math.max(-32768, Math.min(32767, acc / accN));
                    out.write(v & 0xff);
                    out.write((v >> 8) & 0xff);
                    acc = 0;
                    accN = 0;
                    next += step;
                }
            }
        }

        byte[] bytes() {
            return out.toByteArray();
        }
    }

    private static byte[] wav(byte[] pcm) {
        ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + pcm.length)
                .put("WAVE".getBytes(StandardCharsets.US_ASCII)).put("fmt ".getBytes(StandardCharsets.US_ASCII))
                .putInt(16).putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2)
                .putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(pcm.length);
        byte[] out = new byte[44 + pcm.length];
        System.arraycopy(h.array(), 0, out, 0, 44);
        System.arraycopy(pcm, 0, out, 44, pcm.length);
        return out;
    }

    // ---------------------------------------------------------------- IA (Gemini, Groq, Mistral, OpenRouter, OpenAI)

    private static final String TRANSLATOR = "Tu es sous-titreur professionnel. Traduis chaque réplique de film en "
            + "français naturel et concis, en gardant le sens et le ton, tutoiement/vouvoiement cohérents. Les répliques "
            + "se suivent : sers-toi du contexte. Réponds uniquement en JSON : {\"lines\": [{\"i\": numéro, \"t\": \"traduction\"}]} "
            + "avec une entrée pour chaque numéro reçu.";

    private static final String LISTENER = "Tâche : transcrire PUIS TRADUIRE EN FRANÇAIS. Tu es sous-titreur professionnel. "
            + "Écoute cet extrait audio de film. Pour chaque réplique parlée, donne le moment exact où elle commence et "
            + "finit (en secondes depuis le début de l'extrait, avec les dixièmes) et sa traduction EN FRANÇAIS naturel et "
            + "concis (jamais dans la langue d'origine ; si on parle déjà français, recopie la réplique). Donne toutes les "
            + "répliques jusqu'à la fin de l'extrait, même si une phrase est répétée. Ignore musique, chansons et bruits. "
            + "Réponds uniquement en JSON : {\"language\": \"code de la langue parlée (en, fr, it…)\", "
            + "\"lines\": [{\"s\": début, \"e\": fin, \"t\": \"traduction\"}]}";

    /** Un appel à l'IA avec une clé et un modèle donnés. */
    private interface Request {
        String run(String key, String model, AiKeys.Provider provider) throws Exception;
    }

    /** Refus du fournisseur pour cette clé ou ce modèle : on passe au suivant. */
    private static final class KeyException extends IOException {
        final int code;
        final long retryMs;

        KeyException(int code, long retryMs, String message) {
            super(message);
            this.code = code;
            this.retryMs = retryMs;
        }
    }

    /**
     * Essaie la clé choisie. Renvoie null si elle doit laisser la place à une autre (limite atteinte, clé refusée,
     * modèle saturé ou disparu) ; les autres erreurs remontent.
     */
    private String attempt(AiKeys.Pick pick, Request request) throws Exception {
        try {
            return request.run(AiKeys.secret(pick.key), pick.model, pick.provider);
        } catch (KeyException e) {
            long now = System.currentTimeMillis();
            if (e.code == 401 || e.code == 403) AiKeys.refuse(pick.key);
            else if (e.code == 404) AiKeys.limited(pick.key, pick.model, now + 24 * 3_600_000L);
            else AiKeys.limited(pick.key, pick.model, now + Math.max(e.retryMs, 5_000));
            return null;
        }
    }

    private boolean toldWait;

    /** Toutes les clés sont à leur limite : on attend la première libérée, en le disant une fois à l'écran. */
    private void waitFor(long until) throws IOException {
        long wait = until - System.currentTimeMillis();
        if (!toldWait && wait > 20_000) {
            toldWait = true;
            String at = new java.text.SimpleDateFormat("HH:mm", Locale.FRANCE).format(new java.util.Date(until));
            main.post(() -> listener.onInfo("Limite gratuite atteinte sur toutes les clés IA : reprise vers " + at + "."));
        }
        if (!active) throw new IOException("arrêt");
        sleep(Math.max(500, Math.min(wait, 2_000)));
    }

    /** Morceaux traduits par fournisseur, pour le bilan affiché à la fin. */
    private final Map<String, Integer> byProvider = new HashMap<>();

    private void count(String provider) {
        synchronized (byProvider) {
            Integer n = byProvider.get(provider);
            byProvider.put(provider, n == null ? 1 : n + 1);
        }
    }

    private String stats() {
        synchronized (byProvider) {
            if (byProvider.isEmpty()) return "";
            StringBuilder b = new StringBuilder(" (");
            for (Map.Entry<String, Integer> e : byProvider.entrySet()) {
                if (b.length() > 2) b.append(", ");
                b.append(e.getKey()).append(" : ").append(e.getValue());
            }
            return b.append(" morceaux)").toString();
        }
    }

    /** Une réplique, en secondes depuis le début de l'extrait envoyé. */
    private static final class Line {
        final double s, e;
        final String t;

        Line(double s, double e, String t) {
            this.s = s;
            this.e = e;
            this.t = t;
        }
    }

    /**
     * Sous-titres français d'un morceau : [{s, e, t}] en ms absolues. Gemini écoute et traduit en un seul appel ;
     * sinon (pas de clé Gemini, ou toutes à leur limite) Whisper/Voxtral transcrit puis un modèle de texte traduit.
     */
    private JSONArray subtitles(byte[] wav, long offsetMs) throws Exception {
        double length = (wav.length - 44) / (RATE * 2.0);
        String emptyFrom = null;  // modèle Gemini qui n'a rien entendu (on demande un deuxième avis à un autre)
        while (true) {
            if (!active) throw new IOException("arrêt");
            AiKeys.Pick audio = AiKeys.pick(ctx, AiKeys.AUDIO, emptyFrom);
            if (audio.key != null) {
                String text = attempt(audio, (key, model, p) -> geminiAudio(key, model, wav));
                if (text == null) continue;
                java.util.List<Line> got = parseGemini(text);
                if (got.isEmpty() && emptyFrom == null) {
                    emptyFrom = audio.model;
                    continue;
                }
                // Certains modèles s'arrêtent en cours de route : on redemande la suite du morceau (2 fois au plus).
                for (int extra = 0; extra < 2 && !got.isEmpty(); extra++) {
                    double last = got.get(got.size() - 1).e;
                    if (last >= length * 0.6) break;
                    double from = Math.max(0, last - 1);
                    byte[] rest = wavFrom(wav, from);
                    AiKeys.Pick more = AiKeys.pick(ctx, AiKeys.AUDIO, null);
                    if (more.key == null) break;
                    String next = attempt(more, (key, model, p) -> geminiAudio(key, model, rest));
                    if (next == null) break;
                    java.util.List<Line> tail = parseGemini(next);
                    boolean added = false;
                    for (Line l : tail) {
                        if (l.s + from < last - 0.3) continue;
                        got.add(new Line(l.s + from, l.e + from, l.t));
                        added = true;
                    }
                    if (!added) break;
                }
                toldWait = false;
                count("Gemini");
                JSONArray out = new JSONArray();
                for (Line l : got) {
                    out.put(new JSONObject().put("s", offsetMs + Math.round(l.s * 1000))
                            .put("e", offsetMs + Math.round(l.e * 1000)).put("t", l.t));
                }
                return out;
            }
            AiKeys.Pick speech = AiKeys.pick(ctx, AiKeys.SPEECH, null);
            if (speech.key != null) {
                String text = attempt(speech, (key, model, p) -> transcribe(key, model, p, wav));
                if (text != null) {
                    toldWait = false;
                    count(speech.provider.name);
                    return translate(new JSONObject(text), offsetMs);
                }
                continue;
            }
            if (emptyFrom != null) {
                // Aucun autre modèle libre pour un deuxième avis : le morceau est vraiment sans dialogue.
                count("Gemini");
                return new JSONArray();
            }
            if (audio.none && speech.none) {
                throw new FatalException("Aucune clé IA ne permet d'écouter le film (il faut une clé Gemini, Groq ou Mistral).");
            }
            long until = Math.min(audio.none ? Long.MAX_VALUE : audio.waitUntil, speech.none ? Long.MAX_VALUE : speech.waitUntil);
            waitFor(until);
        }
    }

    /** Le son du WAV à partir de « from » secondes, dans un nouveau WAV. */
    private static byte[] wavFrom(byte[] wav, double from) {
        int skip = (int) Math.round(from * RATE) * 2;
        int start = Math.min(wav.length, 44 + skip);
        byte[] pcm = new byte[wav.length - start];
        System.arraycopy(wav, start, pcm, 0, pcm.length);
        return wav(pcm);
    }

    /** Appel de texte (traduction) avec la première clé libre. */
    private String chat(String system, String user) throws Exception {
        while (true) {
            if (!active) throw new IOException("arrêt");
            AiKeys.Pick pick = AiKeys.pick(ctx, AiKeys.CHAT);
            if (pick.none) throw new FatalException("Aucune clé IA ne permet de traduire.");
            if (pick.key == null) {
                waitFor(pick.waitUntil);
                continue;
            }
            String text = attempt(pick, (key, model, p) -> p == AiKeys.GEMINI ? geminiText(key, model, system, user)
                    : openAiChat(key, model, p, system, user));
            if (text != null) return text;
        }
    }

    // ---- Gemini

    private String geminiAudio(String key, String model, byte[] wav) throws Exception {
        JSONObject body = new JSONObject()
                .put("contents", new JSONArray().put(new JSONObject().put("parts", new JSONArray()
                        .put(new JSONObject().put("inline_data", new JSONObject().put("mime_type", "audio/wav")
                                .put("data", android.util.Base64.encodeToString(wav, android.util.Base64.NO_WRAP))))
                        .put(new JSONObject().put("text", LISTENER)))))
                .put("generationConfig", new JSONObject().put("responseMimeType", "application/json")
                        .put("temperature", 0.2).put("maxOutputTokens", 16384));
        return gemini(key, model, body);
    }

    private String geminiText(String key, String model, String system, String user) throws Exception {
        JSONObject body = new JSONObject()
                .put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", system))))
                .put("contents", new JSONArray().put(new JSONObject().put("role", "user")
                        .put("parts", new JSONArray().put(new JSONObject().put("text", user)))))
                .put("generationConfig", new JSONObject().put("responseMimeType", "application/json").put("temperature", 0.2));
        return gemini(key, model, body);
    }

    private String gemini(String key, String model, JSONObject body) throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("x-goog-api-key", key);
        String res = post(AiKeys.GEMINI.base + "/models/" + model + ":generateContent", "application/json",
                body.toString().getBytes(StandardCharsets.UTF_8), headers);
        JSONArray candidates = new JSONObject(res).optJSONArray("candidates");
        if (candidates == null || candidates.length() == 0) throw new IOException("réponse vide de Gemini");
        JSONObject content = candidates.getJSONObject(0).optJSONObject("content");
        JSONArray parts = content == null ? null : content.optJSONArray("parts");
        StringBuilder text = new StringBuilder();
        if (parts != null) {
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.getJSONObject(i);
                if (!part.optBoolean("thought", false)) text.append(part.optString("text", ""));
            }
        }
        if (text.length() == 0) throw new IOException("réponse vide de Gemini");
        return text.toString();
    }

    /**
     * Répliques de la réponse de Gemini, triées. Accepte {"lines": [...]}, [{"lines": [...]}], [{s, e, t}, ...] et
     * même un JSON coupé : chaque réplique complète {…} trouvée est gardée.
     */
    private java.util.List<Line> parseGemini(String text) {
        java.util.List<Line> out = new java.util.ArrayList<>();
        java.util.regex.Matcher lang = java.util.regex.Pattern.compile("\"language\"\\s*:\\s*\"([^\"]*)\"").matcher(text);
        String language = lang.find() ? lang.group(1) : "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{[^{}]*\\}").matcher(text);
        while (m.find()) {
            JSONObject o;
            try {
                o = new JSONObject(m.group());
            } catch (JSONException e) {
                continue;
            }
            String t = first(o, "t", "text", "fr", "translation", "traduction").trim();
            double s = seconds(o.opt(o.has("s") ? "s" : o.has("start") ? "start" : "begin"));
            double e = seconds(o.opt(o.has("e") ? "e" : "end"));
            if (t.isEmpty() || s < 0) continue;
            // Horaires en millisecondes par erreur.
            if (s > CHUNK_MS / 1000.0 + 5 && s < CHUNK_MS + 5000) {
                s /= 1000;
                e /= 1000;
            }
            if (s > CHUNK_MS / 1000.0 + 5) continue;
            if (e <= s) e = s + Math.min(6, 1 + t.length() / 15.0);
            e = Math.min(e, s + 10);
            out.add(new Line(s, e, t));
        }
        java.util.Collections.sort(out, (x, y) -> Double.compare(x.s, y.s));
        noteLanguage(language, out.size());
        return out;
    }

    private static String first(JSONObject o, String... names) {
        for (String n : names) {
            String v = o.optString(n, "");
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    /** Secondes depuis une valeur JSON : 12.5, "12.5", "0:12.5" ou "00:00:12,5". */
    private static double seconds(Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v == null) return -1;
        String str = v.toString().trim().replace(',', '.');
        try {
            double total = 0;
            for (String part : str.split(":")) total = total * 60 + Double.parseDouble(part);
            return total;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Compte les morceaux en français (pour le réglage automatique). */
    private void noteLanguage(String language, int lineCount) {
        if (lineCount < 4) return;
        String l = language == null ? "" : language.trim().toLowerCase(Locale.ROOT);
        if (l.isEmpty()) return;
        if (l.startsWith("fr")) frenchChunks++;
        else otherChunks++;
    }

    // ---- Whisper / Voxtral + traduction (Groq, Mistral, OpenAI, OpenRouter)

    /** Transcription avec les horaires de chaque phrase (format verbose_json de Whisper). */
    private String transcribe(String key, String model, AiKeys.Provider p, byte[] wav) throws Exception {
        String boundary = "----NovaStream" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, boundary, "model", model);
        if (p == AiKeys.MISTRAL) field(body, boundary, "timestamp_granularities", "segment");
        else field(body, boundary, "response_format", "verbose_json");
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"son.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(wav);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + key);
        String res = post(p.base + "/audio/transcriptions", "multipart/form-data; boundary=" + boundary, body.toByteArray(), headers);
        JSONObject json = new JSONObject(res);
        JSONArray segments = json.optJSONArray("segments");
        boolean timed = false;
        if (segments != null) {
            for (int i = 0; i < segments.length() && !timed; i++) {
                JSONObject seg = segments.optJSONObject(i);
                timed = seg != null && seg.has("start") && seg.optString("text", "").trim().length() > 0;
            }
        }
        // Du texte mais pas d'horaires : ce service ne convient pas, on le met de côté pour la journée.
        if (!timed && json.optString("text", "").trim().length() > 20) throw new KeyException(404, 0, "pas d'horaires");
        return res;
    }

    private static void field(ByteArrayOutputStream body, String boundary, String name, String value) throws IOException {
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    private String openAiChat(String key, String model, AiKeys.Provider p, String system, String user) throws Exception {
        JSONObject request = new JSONObject()
                .put("model", model)
                .put("temperature", 0.2)
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", system))
                        .put(new JSONObject().put("role", "user").put("content", user)));
        // Le routeur gratuit d'OpenRouter choisit un modèle qui ne sait pas toujours forcer le JSON.
        if (p != AiKeys.OPENROUTER) request.put("response_format", new JSONObject().put("type", "json_object"));
        if (p.reasoning != null) request.put("reasoning_effort", p.reasoning);
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + key);
        JSONObject res;
        try {
            res = new JSONObject(post(p.base + "/chat/completions", "application/json",
                    request.toString().getBytes(StandardCharsets.UTF_8), headers));
        } catch (KeyException e) {
            throw e;
        } catch (IOException e) {
            // JSON mal formé renvoyé par le modèle : ces répliques seront retentées une fois.
            if (String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains("json")) return "{}";
            throw e;
        }
        return res.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "{}");
    }

    /** Traduit les phrases transcrites en sous-titres français. Renvoie [{s, e, t}] en ms absolues. */
    private JSONArray translate(JSONObject transcript, long offsetMs) throws Exception {
        JSONArray segments = transcript.optJSONArray("segments");
        JSONArray out = new JSONArray();
        if (segments == null || segments.length() == 0) return out;
        java.util.List<JSONObject> kept = new java.util.ArrayList<>();
        for (int i = 0; i < segments.length(); i++) {
            JSONObject s = segments.getJSONObject(i);
            String text = s.optString("text", "").trim();
            // Même règle que Whisper : on n'écarte que le silence certain, pas les répliques peu audibles.
            boolean silence = s.optDouble("no_speech_prob", 0) > 0.6 && s.optDouble("avg_logprob", 0) < -1;
            if (text.isEmpty() || silence) continue;
            kept.add(s);
        }
        if (kept.isEmpty()) return out;
        String language = transcript.optString("language", "").toLowerCase(Locale.ROOT);
        boolean french = language.startsWith("fr");
        noteLanguage(french ? "fr" : language.isEmpty() ? "autre" : language, kept.size());
        String[] fr = new String[kept.size()];
        if (!french) {
            for (int from = 0; from < kept.size(); from += 40) {
                int to = Math.min(kept.size(), from + 40);
                translateBatch(kept, fr, from, to);
                // Deuxième essai pour les répliques oubliées par la traduction.
                for (int i = from; i < to; i++) {
                    if (fr[i] == null) {
                        translateBatch(kept, fr, from, to);
                        break;
                    }
                }
            }
        }
        for (int i = 0; i < kept.size(); i++) {
            JSONObject s = kept.get(i);
            out.put(new JSONObject()
                    .put("s", offsetMs + Math.round(s.getDouble("start") * 1000))
                    .put("e", offsetMs + Math.round(s.getDouble("end") * 1000))
                    .put("t", fr[i] != null ? fr[i] : s.optString("text", "").trim()));
        }
        return out;
    }

    private void translateBatch(java.util.List<JSONObject> kept, String[] fr, int from, int to) throws Exception {
        JSONArray input = new JSONArray();
        for (int i = from; i < to; i++) {
            if (fr[i] == null) input.put(new JSONObject().put("i", i).put("t", kept.get(i).optString("text", "").trim()));
        }
        if (input.length() == 0) return;
        String content = chat(TRANSLATOR, input.toString());
        // Certains modèles entourent le JSON de texte : on garde ce qui est entre la première et la dernière accolade.
        int a = content.indexOf('{'), b = content.lastIndexOf('}');
        if (a < 0 || b <= a) return;
        JSONArray lines;
        try {
            lines = new JSONObject(content.substring(a, b + 1)).optJSONArray("lines");
        } catch (JSONException e) {
            return;
        }
        if (lines == null) return;
        for (int k = 0; k < lines.length(); k++) {
            JSONObject o = lines.optJSONObject(k);
            if (o == null) continue;
            int i = o.optInt("i", -1);
            String t = o.optString("t", "").trim();
            if (i >= from && i < to && !t.isEmpty()) fr[i] = t;
        }
    }

    private String post(String address, String contentType, byte[] body, Map<String, String> headers) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setConnectTimeout(20_000);
        c.setReadTimeout(180_000);
        c.setDoOutput(true);
        c.setRequestMethod("POST");
        for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
        c.setRequestProperty("Content-Type", contentType);
        c.setFixedLengthStreamingMode(body.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body);
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = in == null ? "" : readAll(in);
        String retry = c.getHeaderField("retry-after");
        c.disconnect();
        if (code < 400) return text;
        String lower = text.toLowerCase(Locale.ROOT);
        // Clé refusée (Gemini répond 400 « API key not valid »).
        if (code == 401 || code == 403 || (code == 400 && lower.contains("api key"))) {
            throw new KeyException(401, 0, "clé refusée");
        }
        if (code == 404) throw new KeyException(404, 0, "modèle indisponible");
        if (code == 429 || code == 503 || code == 529) {
            long ms = code == 429 ? 60_000 : 30_000;
            try {
                if (retry != null) ms = (long) (Double.parseDouble(retry.trim()) * 1000);
            } catch (NumberFormatException ignored) {
                // Date HTTP ou valeur inconnue.
            }
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"retryDelay\"\\s*:\\s*\"(\\d+)").matcher(text);
            if (m.find()) ms = Long.parseLong(m.group(1)) * 1000;
            // Quota du jour épuisé, ou crédit OpenAI à zéro : inutile de réessayer avant longtemps.
            if (lower.contains("perday") || lower.contains("per day") || lower.contains("insufficient_quota")) {
                ms = Math.max(ms, 3_600_000L);
            }
            throw new KeyException(429, ms, "limite atteinte");
        }
        String message = "erreur " + code;
        try {
            JSONObject err = new JSONObject(text);
            Object e = err.opt("error");
            if (e instanceof JSONObject) message = ((JSONObject) e).optString("message", message);
            else if (err.has("message")) message = err.optString("message", message);
        } catch (JSONException ignored) {
            // Réponse sans détail.
        }
        throw new IOException(message);
    }

    // ---------------------------------------------------------------- Cache

    private File cacheFile(long chunk) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] d = md.digest(("v4|" + url + "|" + audioLang).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < 8; i++) hex.append(String.format(Locale.ROOT, "%02x", d[i]));
        File dir = new File(ctx.getCacheDir(), "voix-fr");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cache");
        return new File(dir, hex + "-" + chunk + ".json");
    }

    private static String readText(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static void writeText(File f, String text) throws IOException {
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** Erreur qu'un nouvel essai ne corrigera pas (clé, crédit, format…). */
    private static final class FatalException extends Exception {
        FatalException(String message) {
            super(message);
        }
    }
}
