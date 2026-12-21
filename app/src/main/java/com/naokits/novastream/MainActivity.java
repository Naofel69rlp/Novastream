package com.naokits.novastream;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.UiModeManager;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.view.ViewGroup;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceResponse;
import android.os.Bundle;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * Écran principal : l'interface NovaStream (HTML/JS dans assets/web) affichée dans une WebView.
 * La WebView reçoit les touches de la télécommande comme des flèches et la touche Entrée.
 */
public class MainActivity extends Activity {

    /** Adresse interne : l'interface et le relais vers le serveur IPTV sont servis par l'appli elle-même. */
    static final String HOST = "appassets.androidplatform.net";
    static final String START_URL = "https://" + HOST + "/web/index.html";

    private WebView web;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        web.setBackgroundColor(0xFF09090B);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);

        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // L'interface ne quitte jamais ses propres pages.
                return !HOST.equals(request.getUrl().getHost());
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (!HOST.equals(url.getHost())) return null;
                String path = url.getPath() == null ? "" : url.getPath();
                if (path.equals("/api")) {
                    return proxy(url.getQueryParameter("u"), "1".equals(url.getQueryParameter("compact")),
                            "1".equals(url.getQueryParameter("cached")));
                }
                if (path.startsWith("/web/")) return asset(path.substring(1));
                return error(404, "Introuvable");
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // Si l'affichage manque de mémoire, on le relance au lieu de fermer l'appli.
                ViewGroup parent = (ViewGroup) view.getParent();
                if (parent != null) parent.removeView(view);
                view.destroy();
                web = null;
                recreate();
                return true;
            }
        });

        setContentView(web);
        web.loadUrl(START_URL);
        web.requestFocus();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (web != null) {
            web.resumeTimers();
            web.onResume();
        }
    }

    @Override
    protected void onStop() {
        // Lecteur ouvert : l'interface cachée s'arrête complètement (scripts, animations, rendu)
        // pour laisser tout le processeur de la TV à la vidéo.
        if (web != null) {
            web.onPause();
            web.pauseTimers();
        }
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.requestFocus();
            web.evaluateJavascript("window.NS && (NS.focus(), NS.resume && NS.resume())", null);
        }
    }

    @Override
    protected void onPause() {
        // Lecteur ouvert ou appli en arrière-plan : on coupe la musique d'ambiance.
        if (web != null) web.evaluateJavascript("window.NS && NS.pause && NS.pause()", null);
        super.onPause();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // La touche Retour est confiée à l'interface ; si elle n'a rien à fermer, on quitte l'appli.
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && web != null) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                web.evaluateJavascript("window.NS ? NS.back() : false", value -> {
                    if (!"true".equals(value)) finish();
                });
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }

    /**
     * Relais vers le serveur IPTV : la réponse est transmise en flux à la WebView, sans être copiée en mémoire.
     * Pour les grandes listes (films, séries, chaînes), seuls les champs utiles sont gardés (voir JsonCompactor).
     */
    private WebResourceResponse proxy(String target, boolean compact, boolean cachedOnly) {
        if (target == null || !(target.startsWith("http://") || target.startsWith("https://"))) {
            return error(400, "Adresse invalide.");
        }
        // Copie locale de la dernière liste reçue : le catalogue s'affiche sans attendre le serveur,
        // puis l'interface le met à jour en arrière-plan.
        File copy = compact ? catalogFile(target) : null;
        if (cachedOnly) {
            if (copy != null && copy.isFile() && copy.length() > 2) {
                try {
                    return new WebResourceResponse("application/json", "utf-8", 200, "OK", headers(),
                            new BufferedInputStream(new FileInputStream(copy), 64 * 1024));
                } catch (IOException ignored) {
                    // Copie illisible : on répond comme s'il n'y en avait pas.
                }
            }
            return error(404, "Pas de copie locale.");
        }
        try {
            HttpURLConnection c = open(target, UserAgents.index(this));
            int status = c.getResponseCode();
            // Serveur qui refuse l'identifiant du lecteur : on essaie les autres et on retient celui qui passe.
            if (status == 401 || status == 403 || status == 406) {
                int first = UserAgents.index(this);
                for (int k = 1; k < UserAgents.ALL.length; k++) {
                    int i = (first + k) % UserAgents.ALL.length;
                    c.disconnect();
                    c = open(target, i);
                    status = c.getResponseCode();
                    if (status < 400) {
                        UserAgents.remember(this, i);
                        break;
                    }
                }
            }
            if (status < 200 || (status >= 300 && status < 400) || status > 599) {
                return error(502, "Réponse inattendue du serveur (HTTP " + status + ").");
            }
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) in = new ByteArrayInputStream(new byte[0]);
            if (compact && status < 300) in = JsonCompactor.compact(in, copy);
            return new WebResourceResponse("application/json", "utf-8", status, status < 300 ? "OK" : "Error", headers(), in);
        } catch (SocketTimeoutException e) {
            return error(504, "Délai de connexion dépassé. Le serveur ne répond pas.");
        } catch (java.net.UnknownHostException e) {
            return error(502, "Adresse du serveur introuvable. Vérifiez l'URL : votre fournisseur l'a peut-être changée.");
        } catch (java.net.ConnectException e) {
            return error(502, "Le serveur refuse la connexion (serveur en panne ou port incorrect dans l'URL).");
        } catch (javax.net.ssl.SSLException e) {
            return error(502, "Connexion sécurisée impossible (certificat HTTPS). Essayez l'URL en http://.");
        } catch (IOException | RuntimeException e) {
            return error(502, "Impossible de joindre le serveur. Vérifiez l'URL ou votre connexion.");
        }
    }

    /** Fichier de la copie locale d'une liste (nom = empreinte de l'adresse, identifiants compris). */
    private File catalogFile(String target) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(target.getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder();
            for (byte b : d) name.append(String.format("%02x", b & 0xff));
            return new File(new File(getCacheDir(), "catalog"), name + ".json");
        } catch (Exception e) {
            return null;
        }
    }

    private void clearCatalogCache() {
        File[] files = new File(getCacheDir(), "catalog").listFiles();
        if (files != null) for (File f : files) f.delete();
    }

    private WebResourceResponse asset(String path) {
        String mime = path.endsWith(".js") ? "application/javascript"
                : path.endsWith(".css") ? "text/css"
                : path.endsWith(".png") ? "image/png"
                : path.endsWith(".jpg") ? "image/jpeg"
                : path.endsWith(".ogg") ? "audio/ogg"
                : "text/html";
        try {
            return new WebResourceResponse(mime, "utf-8", 200, "OK", headers(), getAssets().open(path));
        } catch (IOException e) {
            return error(404, "Introuvable");
        }
    }

    private static Map<String, String> headers() {
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Cache-Control", "no-store");
        return h;
    }

    private static WebResourceResponse error(int status, String message) {
        byte[] body = ("{\"error\":" + JSONObject.quote(message) + "}").getBytes(StandardCharsets.UTF_8);
        return new WebResourceResponse("application/json", "utf-8", status, "Error", headers(), new ByteArrayInputStream(body));
    }

    /** Requête GET qui suit aussi les redirections http ↔ https (que HttpURLConnection ignore). */
    private HttpURLConnection open(String address, int ua) throws IOException {
        for (int hops = 0; hops < 5; hops++) {
            HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(45000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", UserAgents.ALL[ua]);
            c.setRequestProperty("Accept", "application/json, */*");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                address = new URL(new URL(address), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            return c;
        }
        throw new IOException("Trop de redirections.");
    }

    private void showEditDialog(String id, String title, String value, String kind) {
        if (isFinishing()) return;
        android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        int type = android.text.InputType.TYPE_CLASS_TEXT;
        if ("url".equals(kind)) type |= android.text.InputType.TYPE_TEXT_VARIATION_URI;
        else if ("password".equals(kind)) type |= android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        else type |= android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        input.setInputType(type);
        input.setText(value == null ? "" : value);
        input.setSelection(input.getText().length());
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("Valider", (d, w) -> sendEdited(id, input.getText().toString()))
                .setNegativeButton("Annuler", null)
                .create();
        input.setOnEditorActionListener((v, action, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN;
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE || enter) {
                sendEdited(id, input.getText().toString());
                dialog.dismiss();
                return true;
            }
            return false;
        });
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        dialog.show();
        input.requestFocus();
    }

    private void sendEdited(String id, String text) {
        if (web != null) web.evaluateJavascript("window.NS && NS.edited(" + JSONObject.quote(id) + "," + JSONObject.quote(text) + ")", null);
    }

    /** Fonctions appelées depuis le JavaScript de l'interface (window.Android). */
    private class Bridge {

        /**
         * Saisie d'un champ dans une vraie fenêtre Android : sur TV, les champs de la page ouvrent mal le clavier,
         * et la touche OK de la télécommande faisait sauter au champ suivant. Le texte revient par NS.edited(id, texte).
         */
        @JavascriptInterface
        public void editText(String id, String title, String value, String kind) {
            runOnUiThread(() -> showEditDialog(id, title, value, kind));
        }

        @JavascriptInterface
        public void play(String json) {
            try {
                JSONObject o = new JSONObject(json);
                JSONArray urls = o.getJSONArray("urls");
                JSONArray titles = o.getJSONArray("titles");
                String[] u = new String[urls.length()];
                String[] t = new String[urls.length()];
                for (int i = 0; i < u.length; i++) {
                    u[i] = urls.getString(i);
                    t[i] = titles.optString(i, "");
                }
                Intent intent = new Intent(MainActivity.this, PlayerActivity.class);
                intent.putExtra(PlayerActivity.EXTRA_URLS, u);
                intent.putExtra(PlayerActivity.EXTRA_TITLES, t);
                intent.putExtra(PlayerActivity.EXTRA_INDEX, o.optInt("index", 0));
                intent.putExtra(PlayerActivity.EXTRA_LIVE, o.optBoolean("live", false));
                intent.putExtra(PlayerActivity.EXTRA_SUBTITLE, o.optString("subtitle", ""));
                intent.putExtra(PlayerActivity.EXTRA_AUDIO_LANG, o.optString("audioLang", ""));
                intent.putExtra(PlayerActivity.EXTRA_SUB_LANG, o.optString("subLang", "off"));
                intent.putExtra(PlayerActivity.EXTRA_RESIZE, o.optString("resize", "fit"));
                intent.putExtra(PlayerActivity.EXTRA_DUB, o.optBoolean("dub", false));
                intent.putExtra(PlayerActivity.EXTRA_FIRST_NUMBER, o.optInt("firstNumber", 1));
                JSONArray alts = o.optJSONArray("alts");
                if (alts != null) intent.putExtra(PlayerActivity.EXTRA_ALTS, alts.toString());
                runOnUiThread(() -> {
                    startActivity(intent);
                    overridePendingTransition(0, 0);  // pas d'animation d'ouverture : le lecteur apparaît tout de suite
                });
            } catch (JSONException ignored) {
                // Charge utile invalide : rien à lire.
            }
        }

        /** Efface les copies locales du catalogue (déconnexion). */
        @JavascriptInterface
        public void clearCatalogCache() {
            MainActivity.this.clearCatalogCache();
        }

        /** Téléchargements (voir Downloads) : lancement, suivi, suppression. */
        @JavascriptInterface
        public String download(String json) {
            return Downloads.start(MainActivity.this, json);
        }

        @JavascriptInterface
        public String downloads(String idsJson) {
            return Downloads.status(MainActivity.this, idsJson);
        }

        @JavascriptInterface
        public void removeDownload(String id) {
            Downloads.remove(MainActivity.this, id);
        }

        @JavascriptInterface
        public double freeSpace() {
            return Downloads.freeSpace(MainActivity.this);
        }

        /** Clés IA des sous-titres français (gardées dans l'appli, jamais renvoyées en entier à l'interface). */
        @JavascriptInterface
        public boolean hasOpenAiKey() {
            return AiKeys.any(MainActivity.this);
        }

        /** Ajoute une ou plusieurs clés ; une valeur vide efface tout. Renvoie le nombre de clés nouvelles (-1 : aucune clé). */
        @JavascriptInterface
        public int setOpenAiKey(String key) {
            if (key == null || key.trim().isEmpty()) {
                AiKeys.clear(MainActivity.this);
                return 0;
            }
            return AiKeys.add(MainActivity.this, key);
        }

        /** [{provider, label, state}] : label = début et fin de la clé seulement. */
        @JavascriptInterface
        public String aiKeys() {
            return AiKeys.describe(MainActivity.this);
        }

        @JavascriptInterface
        public void removeAiKey(int index) {
            AiKeys.remove(MainActivity.this, index);
        }

        /** Page web locale pour coller la clé depuis un téléphone ; renvoie son adresse. */
        @JavascriptInterface
        public String startKeyPage() {
            return KeyServer.start(MainActivity.this);
        }

        @JavascriptInterface
        public void stopKeyPage() {
            KeyServer.stop();
        }

        /** Vrai sur Android TV / Google TV / Fire TV : l'interface passe en mode télécommande. */
        @JavascriptInterface
        public boolean isTv() {
            UiModeManager ui = (UiModeManager) getSystemService(UI_MODE_SERVICE);
            if (ui != null && ui.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION) return true;
            PackageManager pm = getPackageManager();
            return pm.hasSystemFeature("amazon.hardware.fire_tv")
                    || !pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN);
        }

        @JavascriptInterface
        public String version() {
            try {
                PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
                return info.versionName;
            } catch (Exception e) {
                return "1.0";
            }
        }
    }
}
