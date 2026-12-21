package com.naokits.novastream;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.upstream.DefaultAllocator;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Réglages du lecteur pour les chaînes en direct (flux IPTV en continu, le plus souvent MPEG-TS).
 *
 * <p>Un flux en direct arrive à la vitesse de lecture : la réserve d'image prise au démarrage reste à peu près
 * la même pendant tout le programme. C'est elle qui absorbe les petits retards du serveur ou du Wi-Fi.
 */
@UnstableApi
final class LiveTuning {

    /** Réserve avant de lancer l'image d'une chaîne (zapping). */
    static final int START_MS = 4000;

    /**
     * Réserve demandée pour repartir après une coupure : elle grandit si la même chaîne recoupe
     * (6 s, puis 9 s, puis 12 s), pour que la suite tienne mieux. Revient à 6 s au changement de chaîne.
     */
    private static final int[] REBUFFER_MS = {6000, 9000, 12000};

    /**
     * Mémoire au-delà de laquelle on repart quoi qu'il arrive : garde-fou contre un blocage, sous la limite du
     * lecteur (environ 144 Mo pour une chaîne avec image). 64 Mo laissent 12 s de réserve même à 40 Mb/s (4K) ;
     * l'ancienne valeur (12 Mo) empêchait la réserve des chaînes 4K de dépasser 6 s.
     */
    private static final long MEMORY_GUARD_BYTES = 64L * 1024 * 1024;

    /** Un flux qui ne reçoit plus rien pendant ce temps est considéré comme coupé et rouvert. */
    static final int READ_TIMEOUT_MS = 10000;
    static final int CONNECT_TIMEOUT_MS = 10000;

    private LiveTuning() {
    }

    /**
     * Films et séries : 2,5 s d'image avant de démarrer et 5 s après une coupure, comme avant la version 1.0.18
     * (1 s et 2 s depuis, ce qui faisait saccader les films dès que le serveur ralentissait un peu). Si le même
     * film recoupe, la réserve demandée grandit (10 s, puis 15 s) pour que la suite passe d'une traite.
     */
    static final int FILM_START_MS = 2500;
    private static final int[] FILM_REBUFFER_MS = {5000, 10000, 15000};
    /** Garde-fou mémoire des films : 15 s de réserve tiennent même pour un film 4K à 40 Mb/s. */
    private static final long FILM_MEMORY_GUARD_BYTES = 96L * 1024 * 1024;

    /** Sans nouvelle coupure pendant ce temps, on repart de la réserve normale. */
    private static final long CALM_RESET_MS = 5 * 60 * 1000;

    /** Réserve du direct. */
    static BufferControl live() {
        return new BufferControl(START_MS, REBUFFER_MS, MEMORY_GUARD_BYTES);
    }

    /** Réserve des films et séries. */
    static BufferControl film() {
        return new BufferControl(FILM_START_MS, FILM_REBUFFER_MS, FILM_MEMORY_GUARD_BYTES);
    }

    /**
     * Gestion de la réserve d'image : réserve normale au démarrage, puis plus grande à chaque nouvelle coupure de
     * la même vidéo (voir {@link #REBUFFER_MS} et {@link #FILM_REBUFFER_MS}).
     */
    static final class BufferControl extends DefaultLoadControl {

        private final int[] rebufferMs;
        private final long memoryGuardBytes;
        private volatile int stalls;
        private boolean waiting;  // fil de lecture uniquement
        private long lastStallEndMs;  // fil de lecture uniquement

        BufferControl(int startMs, int[] rebufferMs, long memoryGuardBytes) {
            super(new DefaultAllocator(/* trimOnReset= */ true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
                    /* minBufferMs= */ 50000,
                    /* maxBufferMs= */ 50000,
                    startMs,
                    rebufferMs[0],
                    DEFAULT_TARGET_BUFFER_BYTES,
                    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
                    DEFAULT_BACK_BUFFER_DURATION_MS,
                    DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME);
            this.rebufferMs = rebufferMs;
            this.memoryGuardBytes = memoryGuardBytes;
        }

        /** Nouvelle chaîne ou nouvel épisode : on repart de la réserve normale. Appelé depuis l'interface. */
        void newChannel() {
            stalls = 0;
        }

        @Override
        public boolean shouldStartPlayback(Parameters parameters) {
            // Une coupure commence : on la compte une seule fois, jusqu'à ce que l'image reparte.
            if (!parameters.rebuffering) {
                waiting = false;
            } else if (!waiting) {
                waiting = true;
                long now = android.os.SystemClock.elapsedRealtime();
                if (stalls > 0 && now - lastStallEndMs > CALM_RESET_MS) stalls = 0;  // longtemps sans coupure
                stalls++;
            }
            boolean start = decide(parameters);
            if (start) {
                if (waiting) lastStallEndMs = android.os.SystemClock.elapsedRealtime();
                waiting = false;
            }
            return start;
        }

        private boolean decide(Parameters p) {
            // Règle de base (réserve de démarrage, puis première valeur de rebufferMs après une coupure).
            if (!super.shouldStartPlayback(p)) return false;
            if (!p.rebuffering || p.targetLiveOffsetUs != C.TIME_UNSET) return true;
            int level = Math.min(Math.max(stalls - 1, 0), rebufferMs.length - 1);
            if (level == 0) return true;
            long bufferedUs = Util.getPlayoutDurationForMediaDuration(p.bufferedDurationUs, p.playbackSpeed);
            return bufferedUs >= rebufferMs[level] * 1000L
                    || getAllocator().getTotalBytesAllocated() >= memoryGuardBytes;
        }
    }

    /**
     * Après une coupure réseau, le lecteur réessaie vite (0 ; 0,5 ; 1 ; 1,5 puis toutes les 2 s, au lieu
     * d'attendre jusqu'à 5 s) et plus longtemps (10 essais au lieu de 6) avant d'abandonner.
     */
    static final class ErrorPolicy extends DefaultLoadErrorHandlingPolicy {

        ErrorPolicy() {
            super(/* minimumLoadableRetryCount= */ 10);
        }

        @Override
        public long getRetryDelayMsFor(LoadErrorInfo loadErrorInfo) {
            long delay = super.getRetryDelayMsFor(loadErrorInfo);
            if (delay == C.TIME_UNSET) return delay;  // erreur définitive (contenu illisible…) : pas d'essai
            return Math.min((loadErrorInfo.errorCount - 1) * 500L, 2000L);
        }
    }

    /**
     * Flux en direct sans fin connue : si le serveur ferme la connexion après avoir envoyé de l'image, ce n'est
     * pas la fin du programme. On le signale comme une coupure, pour que le lecteur rouvre la même chaîne
     * (au lieu de s'arrêter ou de passer tout seul à la chaîne suivante).
     */
    static final class EndlessDataSource implements DataSource {

        static DataSource.Factory factory(DataSource.Factory upstream) {
            return () -> new EndlessDataSource(upstream.createDataSource());
        }

        private final DataSource upstream;
        private DataSpec dataSpec;  // null tant que rien n'est ouvert
        private boolean endless;
        private long bytesRead;

        private EndlessDataSource(DataSource upstream) {
            this.upstream = upstream;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            upstream.addTransferListener(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            this.dataSpec = dataSpec;
            bytesRead = 0;
            long length = upstream.open(dataSpec);
            endless = length == C.LENGTH_UNSET && dataSpec.length == C.LENGTH_UNSET;
            return length;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = upstream.read(buffer, offset, length);
            if (read == C.RESULT_END_OF_INPUT) {
                if (endless && bytesRead > 0 && dataSpec != null) {
                    throw new HttpDataSource.HttpDataSourceException("Flux en direct fermé par le serveur",
                            dataSpec, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                            HttpDataSource.HttpDataSourceException.TYPE_READ);
                }
                return read;
            }
            bytesRead += read;
            return read;
        }

        @Override
        public Uri getUri() {
            return upstream.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return upstream.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            upstream.close();
        }
    }

    /**
     * Erreurs après lesquelles une chaîne qui jouait déjà peut être simplement rouverte : coupure réseau, flux
     * abîmé, décodeur ou sortie audio perturbés. Pas les erreurs qui reviendraient à coup sûr (adresse
     * introuvable, accès interdit en clair, format non pris en charge).
     */
    static boolean isRecoverable(PlaybackException error) {
        int c = error.errorCode;
        if (c == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
                || c == PlaybackException.ERROR_CODE_IO_NO_PERMISSION
                || c == PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED) {
            return false;
        }
        return (c >= 1000 && c < 3000)
                || c == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                || c == PlaybackException.ERROR_CODE_DECODING_FAILED
                || c == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
                || c == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED;
    }

    /** Compte les octets reçus du réseau par le lecteur (fil de chargement). */
    static final class Meter implements TransferListener {

        private final AtomicLong bytes = new AtomicLong();

        long total() {
            return bytes.get();
        }

        @Override
        public void onTransferInitializing(DataSource source, DataSpec dataSpec, boolean isNetwork) {
        }

        @Override
        public void onTransferStart(DataSource source, DataSpec dataSpec, boolean isNetwork) {
        }

        @Override
        public void onBytesTransferred(DataSource source, DataSpec dataSpec, boolean isNetwork, int bytesTransferred) {
            if (isNetwork) bytes.addAndGet(bytesTransferred);
        }

        @Override
        public void onTransferEnd(DataSource source, DataSpec dataSpec, boolean isNetwork) {
        }
    }

    /**
     * Compare, seconde par seconde, le débit reçu et le débit que demande la chaîne (octets reçus pour chaque
     * seconde de vidéo chargée), pour expliquer à l'écran pourquoi une chaîne charge.
     */
    static final class Diagnosis {

        private static final int SIZE = 30;  // 30 s d'historique
        private final long[] timeMs = new long[SIZE];
        private final long[] bytes = new long[SIZE];
        private final long[] loadedMs = new long[SIZE];
        private int count;
        private int last = -1;

        void reset() {
            count = 0;
            last = -1;
        }

        /** Une mesure : heure (ms), octets reçus depuis le début (cumul), position chargée dans la vidéo (ms). */
        void add(long nowMs, long totalBytes, long bufferedPositionMs) {
            // Reconnexion ou changement de chaîne : la position chargée repart de zéro, on oublie l'historique.
            if (count > 0 && bufferedPositionMs + 1000 < loadedMs[last]) reset();
            last = (last + 1) % SIZE;
            timeMs[last] = nowMs;
            bytes[last] = totalBytes;
            loadedMs[last] = bufferedPositionMs;
            if (count < SIZE) count++;
        }

        private int back(int steps) {
            return ((last - steps) % SIZE + SIZE) % SIZE;
        }

        /** Débit reçu sur les {@code seconds} dernières secondes, en Mb/s ; -1 sans assez de mesures. */
        double receivedMbps(int seconds) {
            int steps = Math.min(seconds, count - 1);
            if (steps < 3) return -1;
            int first = back(steps);
            long dt = timeMs[last] - timeMs[first];
            if (dt <= 0) return -1;
            return (bytes[last] - bytes[first]) * 8.0 / dt / 1000.0;
        }

        /** Débit que demande la chaîne, en Mb/s (sur tout l'historique) ; -1 si pas encore assez de vidéo. */
        double neededMbps() {
            if (count < 2) return -1;
            int first = back(count - 1);
            long media = loadedMs[last] - loadedMs[first];
            if (media < 5000) return -1;
            return (bytes[last] - bytes[first]) * 8.0 / media / 1000.0;
        }

        /** Texte à afficher pendant un chargement qui dure, ou null si on ne sait rien de sûr. */
        String explain() {
            double got = receivedMbps(6);
            if (got < 0) return null;
            if (got < 0.2) {
                return "La chaîne n'envoie plus rien pour l'instant. Elle reprendra toute seule dès que son serveur répond.";
            }
            double need = neededMbps();
            if (need > 0 && got < need * 0.9) {
                return String.format(java.util.Locale.FRANCE,
                        "Débit trop faible pour cette chaîne : %.1f Mb/s reçus, elle en demande environ %.1f. "
                                + "Ça vient du Wi-Fi de la TV ou du serveur de l'abonnement. "
                                + "La version HD de la chaîne demande beaucoup moins.", got, need);
            }
            return null;
        }
    }
}
