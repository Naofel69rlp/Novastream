package com.naokits.novastream;

import android.net.Uri;

import androidx.annotation.Nullable;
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

    /** Mémoire au-delà de laquelle on repart quoi qu'il arrive (garde-fou, jamais atteint en pratique). */
    private static final long MEMORY_GUARD_BYTES = 12L * 1024 * 1024;

    /** Un flux qui ne reçoit plus rien pendant ce temps est considéré comme coupé et rouvert. */
    static final int READ_TIMEOUT_MS = 10000;
    static final int CONNECT_TIMEOUT_MS = 10000;

    private LiveTuning() {
    }

    /** Gestion de la réserve pour le direct (voir {@link #REBUFFER_MS}). */
    static final class LiveLoadControl extends DefaultLoadControl {

        private volatile int stalls;
        private boolean waiting;  // fil de lecture uniquement

        LiveLoadControl() {
            super(new DefaultAllocator(/* trimOnReset= */ true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
                    /* minBufferMs= */ 50000,
                    /* maxBufferMs= */ 50000,
                    START_MS,
                    REBUFFER_MS[0],
                    DEFAULT_TARGET_BUFFER_BYTES,
                    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
                    DEFAULT_BACK_BUFFER_DURATION_MS,
                    DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME);
        }

        /** Nouvelle chaîne : on repart de la réserve normale. Appelé depuis l'interface. */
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
                stalls++;
            }
            boolean start = decide(parameters);
            if (start) waiting = false;
            return start;
        }

        private boolean decide(Parameters p) {
            // Règle de base : 4 s au démarrage, 6 s après une coupure.
            if (!super.shouldStartPlayback(p)) return false;
            if (!p.rebuffering || p.targetLiveOffsetUs != C.TIME_UNSET) return true;
            int level = Math.min(Math.max(stalls - 1, 0), REBUFFER_MS.length - 1);
            if (level == 0) return true;
            long bufferedUs = Util.getPlayoutDurationForMediaDuration(p.bufferedDurationUs, p.playbackSpeed);
            return bufferedUs >= REBUFFER_MS[level] * 1000L
                    || getAllocator().getTotalBytesAllocated() >= MEMORY_GUARD_BYTES;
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
        @Nullable private DataSpec dataSpec;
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

        @Nullable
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
}
