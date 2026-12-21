package com.naokits.novastream;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Clés IA des sous-titres français. Il y a les clés intégrées à l'appli au moment de la compilation (fichier
 * assets/ia.bin écrit par GitHub Actions à partir des secrets du dépôt, jamais dans le code) et celles ajoutées sur
 * l'appareil. Le fournisseur se reconnaît au début de la clé. Quand une clé atteint sa limite gratuite, la suivante
 * prend le relais, et elle revient d'elle-même quand sa limite est levée.
 */
final class AiKeys {

    /** Ce qu'un appel demande à l'IA. */
    static final String AUDIO = "audio";    // son → sous-titres français directement (Gemini)
    static final String SPEECH = "speech";  // son → texte avec horaires (Whisper, Voxtral)
    static final String CHAT = "chat";      // traduction du texte

    /** Un fournisseur d'IA. */
    static final class Provider {
        final String name;
        final String base;
        /** Modèles par type d'appel (null : ce fournisseur ne le fait pas), du préféré au secours. */
        final String[] audio;
        final String speech;
        final String[] chat;
        final String reasoning;

        Provider(String name, String base, String[] audio, String speech, String[] chat, String reasoning) {
            this.name = name;
            this.base = base;
            this.audio = audio;
            this.speech = speech;
            this.chat = chat;
            this.reasoning = reasoning;
        }

        String[] models(String kind) {
            if (AUDIO.equals(kind)) return audio;
            if (SPEECH.equals(kind)) return speech == null ? null : new String[]{speech};
            return chat;
        }
    }

    // Gemini « flash-lite » : rapide, gratuit (environ 500 demandes par jour et par modèle), écoute et traduit en un
    // seul appel. 3.5 d'abord : c'est celui qui va le plus sûrement jusqu'au bout d'un morceau de 3 minutes.
    static final Provider GEMINI = new Provider("Gemini", "https://generativelanguage.googleapis.com/v1beta",
            new String[]{"gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-flash-lite-latest"},
            null,
            new String[]{"gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-flash-lite-latest"}, null);
    static final Provider GROQ = new Provider("Groq", "https://api.groq.com/openai/v1", null,
            "whisper-large-v3-turbo", new String[]{"openai/gpt-oss-120b"}, "low");
    static final Provider MISTRAL = new Provider("Mistral", "https://api.mistral.ai/v1", null,
            "voxtral-mini-latest", new String[]{"mistral-small-latest"}, null);
    static final Provider OPENROUTER = new Provider("OpenRouter", "https://openrouter.ai/api/v1", null,
            null, new String[]{"openrouter/free"}, null);
    static final Provider OPENAI = new Provider("OpenAI", "https://api.openai.com/v1", null,
            "whisper-1", new String[]{"gpt-4o-mini"}, null);

    /** Ordre d'essai : les gratuits d'abord, OpenAI (payant) en dernier. */
    private static final Provider[] ORDER = {GEMINI, GROQ, MISTRAL, OPENROUTER, OPENAI};

    static final String PREFS = "novastream";
    private static final String KEY_LIST = "ia_keys";
    private static final String KEY_OLD = "openai";

    /** Clé + modèle → heure (ms) avant laquelle on ne s'en sert plus (limite atteinte). */
    private static final Map<String, Long> blockedUntil = new HashMap<>();
    private static final Map<String, Boolean> refused = new HashMap<>();
    private static final Map<String, Integer> turns = new HashMap<>();
    private static List<String> builtIn;

    private AiKeys() {}

    /** Fournisseur d'après le début de la clé (null : clé inconnue). */
    static Provider provider(String key) {
        if (key.startsWith("AIza") || key.startsWith("AQ.")) return GEMINI;
        if (key.startsWith("gsk_")) return GROQ;
        if (key.startsWith("sk-or-")) return OPENROUTER;
        if (key.startsWith("mstrl_") || key.startsWith("mistral:")) return MISTRAL;
        if (key.startsWith("sk-")) return OPENAI;
        return null;
    }

    /** Clé telle qu'envoyée au fournisseur (sans le préfixe « mistral: » ajouté pour la reconnaître). */
    static String secret(String key) {
        return key.startsWith("mistral:") ? key.substring(8) : key;
    }

    static boolean looksValid(String key) {
        return key != null && key.length() >= 20 && !key.contains(" ") && provider(key) != null;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Clés intégrées à l'APK (fichier assets/ia.bin, absent si le dépôt n'a pas de secret). */
    static synchronized List<String> builtIn(Context ctx) {
        if (builtIn != null) return builtIn;
        List<String> out = new ArrayList<>();
        try (InputStream in = ctx.getAssets().open("ia.bin")) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            byte[] raw = Base64.decode(buf.toByteArray(), Base64.DEFAULT);
            byte[] mask = "NaoStream·sous-titres".getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < raw.length; i++) raw[i] ^= mask[i % mask.length];
            for (String k : new String(raw, StandardCharsets.UTF_8).split("[\\s,;]+")) {
                k = k.trim();
                if (looksValid(k) && !out.contains(k)) out.add(k);
            }
        } catch (Exception ignored) {
            // Pas de clé intégrée.
        }
        builtIn = out;
        return out;
    }

    /** Clés ajoutées sur cet appareil (l'ancienne clé OpenAI unique est reprise). */
    static synchronized List<String> mine(Context ctx) {
        SharedPreferences p = prefs(ctx);
        List<String> out = new ArrayList<>();
        for (String k : (p.getString(KEY_LIST, "") + "\n" + p.getString(KEY_OLD, "")).split("\n")) {
            k = k.trim();
            if (looksValid(k) && !out.contains(k)) out.add(k);
        }
        return out;
    }

    /** Toutes les clés utilisables : celles de l'appareil puis celles intégrées. */
    static synchronized List<String> all(Context ctx) {
        List<String> out = new ArrayList<>(mine(ctx));
        for (String k : builtIn(ctx)) if (!out.contains(k)) out.add(k);
        return out;
    }

    private static void save(Context ctx, List<String> keys) {
        StringBuilder b = new StringBuilder();
        for (String k : keys) b.append(k).append('\n');
        prefs(ctx).edit().putString(KEY_LIST, b.toString().trim()).remove(KEY_OLD).apply();
    }

    static boolean any(Context ctx) {
        return !all(ctx).isEmpty();
    }

    /**
     * Ajoute une ou plusieurs clés (séparées par des espaces, virgules ou retours à la ligne).
     * Renvoie le nombre de clés nouvelles, ou -1 si rien ne ressemble à une clé.
     */
    static synchronized int add(Context ctx, String text) {
        if (text == null) return -1;
        List<String> keys = mine(ctx);
        int found = 0, added = 0;
        for (String k : text.split("[\\s,;]+")) {
            k = k.trim();
            if (!looksValid(k)) continue;
            found++;
            if (!keys.contains(k)) {
                keys.add(k);
                added++;
            }
            refused.remove(k);
            clearBlocks(k);
        }
        if (found == 0) return -1;
        save(ctx, keys);
        return added;
    }

    static synchronized void remove(Context ctx, int index) {
        List<String> keys = mine(ctx);
        if (index >= 0 && index < keys.size()) keys.remove(index);
        save(ctx, keys);
    }

    /** Efface les clés de l'appareil (les clés intégrées restent). */
    static synchronized void clear(Context ctx) {
        prefs(ctx).edit().remove(KEY_LIST).remove(KEY_OLD).apply();
        blockedUntil.clear();
        refused.clear();
    }

    /** Liste pour l'interface : jamais la clé entière. index = -1 pour une clé intégrée (non retirable). */
    static synchronized String describe(Context ctx) {
        JSONArray out = new JSONArray();
        List<String> mine = mine(ctx);
        long now = System.currentTimeMillis();
        for (String k : all(ctx)) {
            String state = "ok";
            if (Boolean.TRUE.equals(refused.get(k))) {
                state = "refused";
            } else {
                for (Map.Entry<String, Long> e : blockedUntil.entrySet()) {
                    if (e.getKey().startsWith(k + "|") && e.getValue() > now) state = "limit";
                }
            }
            boolean own = mine.contains(k);
            try {
                out.put(new JSONObject().put("provider", provider(k).name).put("state", state)
                        .put("index", own ? mine.indexOf(k) : -1)
                        .put("label", own ? k.substring(0, Math.min(6, k.length())) + "…" + k.substring(Math.max(0, k.length() - 4))
                                : "intégrée à l'appli"));
            } catch (JSONException ignored) {
                // Impossible avec des chaînes.
            }
        }
        return out.toString();
    }

    private static void clearBlocks(String key) {
        List<String> gone = new ArrayList<>();
        for (String id : blockedUntil.keySet()) if (id.startsWith(key + "|")) gone.add(id);
        for (String id : gone) blockedUntil.remove(id);
    }

    /** Une clé et le modèle à utiliser, ou l'heure où le premier se libère. */
    static final class Pick {
        final String key;
        final String model;
        final Provider provider;
        final long waitUntil;
        /** Aucune clé ne sait faire ce type d'appel (ou toutes sont refusées). */
        final boolean none;

        Pick(String key, String model, Provider provider, long waitUntil, boolean none) {
            this.key = key;
            this.model = model;
            this.provider = provider;
            this.waitUntil = waitUntil;
            this.none = none;
        }
    }

    /**
     * Clé + modèle libres pour ce type d'appel, dans l'ordre des fournisseurs (gratuits d'abord). Les clés d'un même
     * fournisseur servent chacune à leur tour, pour répartir les limites gratuites.
     */
    static Pick pick(Context ctx, String kind) {
        return pick(ctx, kind, null);
    }

    /** Comme pick(ctx, kind), sans le modèle « exclude » (pour demander un deuxième avis à un autre modèle). */
    static synchronized Pick pick(Context ctx, String kind, String exclude) {
        List<String> keys = all(ctx);
        long now = System.currentTimeMillis();
        long soonest = Long.MAX_VALUE;
        for (Provider p : ORDER) {
            String[] models = p.models(kind);
            if (models == null) continue;
            List<String> mineFor = new ArrayList<>();
            for (String k : keys) if (provider(k) == p && !Boolean.TRUE.equals(refused.get(k))) mineFor.add(k);
            if (mineFor.isEmpty()) continue;
            int turn = turns.containsKey(p.name) ? turns.get(p.name) : 0;
            for (int i = 0; i < mineFor.size(); i++) {
                String k = mineFor.get((turn + i) % mineFor.size());
                for (String m : models) {
                    if (m.equals(exclude)) continue;
                    Long until = blockedUntil.get(k + "|" + m);
                    if (until != null && until > now) {
                        soonest = Math.min(soonest, until);
                        continue;
                    }
                    turns.put(p.name, turn + i + 1);
                    return new Pick(k, m, p, 0, false);
                }
            }
        }
        return new Pick(null, null, null, soonest == Long.MAX_VALUE ? 0 : soonest, soonest == Long.MAX_VALUE);
    }

    /** Ce modèle a atteint sa limite avec cette clé. */
    static synchronized void limited(String key, String model, long untilMs) {
        blockedUntil.put(key + "|" + model, untilMs);
    }

    static synchronized void refuse(String key) {
        refused.put(key, true);
    }
}
