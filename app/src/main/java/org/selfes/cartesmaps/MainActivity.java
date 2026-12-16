/*
Copyright (c) 2017-2019 Divested Computing Group

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU Affero General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU Affero General Public License for more details.

You should have received a copy of the GNU Affero General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/
package org.selfes.cartesmaps;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.woheller69.freeDroidWarn.FreeDroidWarn;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONObject;
import org.json.JSONException;
import android.webkit.JavascriptInterface;
import android.graphics.Bitmap;

public class MainActivity extends Activity {

    private WebView mapsWebView = null;
    private WebSettings mapsWebSettings = null;
    private CookieManager mapsCookieManager = null;
    private final Context context = this;
    private LocationManager locationManager;

    private static final ArrayList<String> allowedDomains = new ArrayList<String>();
    private static final ArrayList<String> allowedDomainsStart = new ArrayList<String>();
    private static final ArrayList<String> allowedDomainsEnd = new ArrayList<String>();
    private static final ArrayList<String> blockedURLs = new ArrayList<String>();

    private static final String TAG = "CartesWV";
    private static LocationListener locationListenerGPS;
    private static final boolean canUseLocation = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M;
    // cartes.app keeps favourites, history, map style and the language cookie in the WebView's storage.
    // Set to true to restore the old "forget everything on every start" behaviour.
    private static final boolean CLEAR_WEBVIEW_DATA_ON_START = false;
    private static final String PREF_FILE = "maps_prefs";
    private static final String KEY_LANGUAGE = "saved_language";

    // true while our explanation dialog or the system permission dialog is on screen
    private volatile boolean permissionRequestPending = false;
    private Location lastFix;
    private final Object fixLock = new Object();

    private static final String GEO_ORIGIN = "https://cartes.app";
    // Time of the last real touch on the screen. This is how we tell "user tapped the locate
    // button" from "the page called geolocation on its own" (cartes.app does that ~2 s after load).
    private volatile long lastTouchMs = 0;
    private static final long TOUCH_WINDOW_MS = 2000;
    // WebView-level geolocation prompts waiting for the Android permission answer (UI thread only)
    private final List<GeolocationPermissions.Callback> pendingGeoCallbacks = new ArrayList<>();

    private static final String SAVE_LOCATE_BTN_JS =
            "document.querySelectorAll('.maplibregl-ctrl-geolocate').forEach(function(b){" +
                    "b.dataset.wvTitle=b.title;b.dataset.wvAria=b.getAttribute('aria-label')||'';});";
    // MapLibre disables the locate button for good after a PERMISSION_DENIED error: undo that.
    private static final String RESTORE_LOCATE_BTN_JS =
            "document.querySelectorAll('.maplibregl-ctrl-geolocate').forEach(function(b){" +
                    "b.disabled=false;if(b.dataset.wvTitle){b.title=b.dataset.wvTitle;" +
                    "b.setAttribute('aria-label',b.dataset.wvAria);}});";

    private boolean recentUserTouch() {
        long t = lastTouchMs;
        return t != 0 && SystemClock.elapsedRealtime() - t < TOUCH_WINDOW_MS;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int a = ev.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_UP) lastTouchMs = SystemClock.elapsedRealtime();
        return super.dispatchTouchEvent(ev);
    }

    /*
     * Replaces navigator.geolocation in the page. Rules:
     *  - Android permission is only requested when the call happens right after a real touch
     *    (= the user tapped the locate button, see recentUserTouch()). Calls made by the page on its own, e.g. the
     *    automatic locate 2 s after load on mobile, never open a dialog.
     *  - A refusal is reported to the page as PERMISSION_DENIED (this stops the spinner), and
     *    MapLibre's locate button, which it disables permanently after that error, is re-enabled,
     *    so the next tap asks again.
     */
    private static final String GEO_SHIM =
            "(function(){" +
                    "if(typeof CartesWVGps==='undefined'||navigator.__gmapsWvShim)return;" +
                    "navigator.__gmapsWvShim=true;" +

                    // 'denied' | 'pending' | fix object | null (= no fix yet)
                    "function parse(){try{var s=CartesWVGps.getFix();if(s==='denied'||s==='pending')return s;return s?JSON.parse(s):null}catch(e){return null}}" +
                    // GeolocationPosition / GeolocationCoordinates look-alike. cartes.app calls position.toJSON()
                    // (navigation mode), so both objects need a (non-enumerable) toJSON like the real ones.
                    "function pos(f){" +
                    "var c={latitude:f.lat,longitude:f.lon,accuracy:f.acc," +
                    "altitude:(f.alt==null)?null:f.alt,altitudeAccuracy:null," +
                    "heading:(f.head==null||isNaN(f.head))?null:f.head," +
                    "speed:(f.speed==null)?null:f.speed};" +
                    "var p={coords:c,timestamp:f.t};" +
                    "function cj(){return {latitude:c.latitude,longitude:c.longitude,accuracy:c.accuracy," +
                    "altitude:c.altitude,altitudeAccuracy:c.altitudeAccuracy,heading:c.heading,speed:c.speed};}" +
                    "Object.defineProperty(c,'toJSON',{value:cj});" +
                    "Object.defineProperty(p,'toJSON',{value:function(){return {coords:cj(),timestamp:p.timestamp};}});" +
                    "return p;}" +
                    // report denial, then undo MapLibre's permanent disabling of the locate button
                    "function deny(err){" +
                    "var bs=document.querySelectorAll('.maplibregl-ctrl-geolocate'),sv=[],i;" +
                    "for(i=0;i<bs.length;i++)sv.push([bs[i].title,bs[i].getAttribute('aria-label')]);" +
                    "if(err)err({code:1,message:'Permission denied'});" +
                    "for(i=0;i<bs.length;i++){bs[i].disabled=false;bs[i].title=sv[i][0];if(sv[i][1]!=null)bs[i].setAttribute('aria-label',sv[i][1]);}" +
                    "}" +
                    "function once(ok,err,opts){" +
                    "var limit=(opts&&opts.timeout)||60000,deadline=Date.now()+limit;" +
                    "(function poll(){var f=parse();" +
                    "if(f==='denied'){deny(err);return;}" +
                    "if(f==='pending'){deadline=Date.now()+limit;setTimeout(poll,300);return;}" +
                    "if(f){ok(pos(f));return;}" +
                    "if(Date.now()>deadline){err&&err({code:3,message:'Timeout waiting for GPS fix'});return;}" +
                    "setTimeout(poll,500);})();" +
                    "}" +
                    "var seq=0,timers={};" +
                    "var geo={" +
                    "getCurrentPosition:function(ok,err,opts){CartesWVGps.requestStart();setTimeout(function(){once(ok,err,opts)},0);}," +
                    "watchPosition:function(ok,err,opts){CartesWVGps.requestStart();" +
                    "var id=++seq,lastT=0;" +
                    "function tick(){if(!timers[id])return;var f=parse();" +
                    "if(f==='denied'){clearInterval(timers[id]);delete timers[id];deny(err);return;}" +
                    "if(f&&f!=='pending'&&f.t!==lastT){lastT=f.t;ok(pos(f));}" +
                    "}" +
                    "timers[id]=setInterval(tick,1000);setTimeout(tick,0);return id;}," +
                    "clearWatch:function(id){if(timers[id]){clearInterval(timers[id]);delete timers[id];}}" +
                    "};" +
                    // navigator.geolocation is a read-only getter on Navigator.prototype: a plain assignment
                    // is silently ignored, so define an own property that shadows it
                    "try{Object.defineProperty(navigator,'geolocation',{value:geo,configurable:true,enumerable:true});}" +
                    "catch(e){try{navigator.geolocation=geo;}catch(e2){}}" +
                    "if(navigator.permissions&&navigator.permissions.query){" +
                    "var oq=navigator.permissions.query.bind(navigator.permissions);" +
                    "navigator.permissions.query=function(d){" +
                    "if(d&&d.name==='geolocation'){return Promise.resolve({state:'granted',onchange:null," +
                    "addEventListener:function(){},removeEventListener:function(){},dispatchEvent:function(){return false;}});}" +
                    "return oq(d);};}" +
                    "})();";

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();     // persist cookies (e.g. the language choice)
        if (canUseLocation && locationListenerGPS != null) removeLocationListener();
    }

    @Override
    protected void onResume() {
        super.onResume();

        if (canUseLocation) {
            locationListenerGPS = getNewLocationListener();
            locationManager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            registerLocationUpdates();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if(WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING) && Build.VERSION.SDK_INT >= 29) {
            boolean nightMode = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(mapsWebSettings, nightMode);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        String urlToLoad = "https://cartes.app";
        Intent startIntent = getIntent();
        Uri startData = startIntent != null ? startIntent.getData() : null;
        if (startData == null) {
            Log.d(TAG, "No URL passed. Opening homepage instead.");
        } else if ("https".equals(startData.getScheme()) && "cartes.app".equals(startData.getHost())) {
            urlToLoad = startData.toString();
        } else if ("geo".equals(startData.getScheme())) {
            // cartes.app's parseGeoUri() expects the complete "geo:..." string as the value of ?geo=
            urlToLoad = "https://cartes.app/?geo=" + Uri.encode(startData.toString());
        } else {
            Log.d(TAG, "Ignoring unsupported URL " + startData + ". Opening homepage instead.");
        }

        // Append saved language if available (only if user hasn’t explicitly provided a URL with hl=)
        if (getSavedLanguage() != null) {
            // Avoid duplication: only append if no hl= exists yet in URL
            if (!urlToLoad.contains("&hl=") && !urlToLoad.contains("?hl=")) {
                String separator = (urlToLoad.contains("?")) ? "&" : "?";
                urlToLoad += separator + "hl=" + getSavedLanguage();
                Log.d(TAG, "Appending saved language: " + urlToLoad);
            }
        }

        //Create the WebView
        mapsWebView = findViewById(R.id.mapsWebView);

        //Set cookie options
        mapsCookieManager = CookieManager.getInstance();
        resetWebView(false);
        mapsCookieManager.setAcceptCookie(true);
        mapsCookieManager.setAcceptThirdPartyCookies(mapsWebView, false);
        //mapsCookieManager.setCookie(".google.com", "SOCS=CAI;");
        initURLs();

        //Lister for Link sharing
        initShareLinkListener();

        //Give location access
        mapsWebView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                boolean touched = recentUserTouch();
                Log.d(TAG, "onGeolocationPermissionsShowPrompt origin=" + origin
                        + " osPermission=" + hasLocationPermission() + " recentTouch=" + touched);
                if (!GEO_ORIGIN.equals(origin)) {
                    callback.invoke(origin, false, false);
                    return;
                }
                if (hasLocationPermission()) {
                    callback.invoke(origin, true, false);
                    return;
                }
                // Page asked on its own (nobody tapped): answer "denied" without any dialog and
                // make sure the locate button is usable again.
                if (!touched && !permissionRequestPending) {
                    denyGeoCallback(callback);
                    return;
                }
                pendingGeoCallbacks.add(callback);
                if (!permissionRequestPending) {
                    permissionRequestPending = true;
                    showLocationPermissionDialog();
                }
            }
        });

        mapsWebView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(final WebView view, WebResourceRequest request) {
                if (request.getUrl().toString().equals("about:blank")) {
                    return null;
                }
                if (!request.getUrl().toString().startsWith("https://")) {
                    Log.d(TAG, "[shouldInterceptRequest][NON-HTTPS] Blocked access to " + request.getUrl().toString());
                    return new WebResourceResponse("text/javascript", "UTF-8", null); //Deny URLs that aren't HTTPS
                }
                boolean allowed = false;
                for (String url : allowedDomains) {
                    if (request.getUrl().getHost().equals(url)) {
                        allowed = true;
                    }
                }
                for (String url : allowedDomainsStart) {
                    if (request.getUrl().getHost().startsWith(url)) {
                        allowed = true;
                    }
                }
                for (String url : allowedDomainsEnd) {
                    if (request.getUrl().getHost().endsWith(url)) {
                        allowed = true;
                    }
                }
                if (!allowed) {
                    Log.d(TAG, "[shouldInterceptRequest][NOT ON ALLOWLIST] Blocked access to " + request.getUrl().getHost());
                    return new WebResourceResponse("text/javascript", "UTF-8", null); //Deny URLs not on ALLOWLIST
                }
                for (String url : blockedURLs) {
                    if (request.getUrl().toString().contains(url)) {
                        if (request.getUrl().toString().contains("/log204?")) {
                            Log.d(TAG, "[shouldInterceptRequest][ON DENYLIST] Blocked access to a log204 request");
                        } else {
                            Log.d(TAG, "[shouldInterceptRequest][ON DENYLIST] Blocked access to " + request.getUrl().toString());
                        }
                        return new WebResourceResponse("text/javascript", "UTF-8", null); //Deny URLs on DENYLIST
                    }
                }
                return null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request.getUrl().toString().equals("about:blank")) {
                    return false;
                }
                if (request.getUrl().toString().startsWith("tel:")) {
                    Intent dial = new Intent(Intent.ACTION_DIAL, request.getUrl());
                    try {
                        startActivity(dial);
                    } catch (ActivityNotFoundException e) {
                        Toast.makeText(context, R.string.no_app_installed, Toast.LENGTH_SHORT).show();
                    }
                    return true;
                }
                if (!request.getUrl().toString().startsWith("https://")) {
                    Log.d(TAG, "[shouldOverrideUrlLoading][NON-HTTPS] Blocked access to " + request.getUrl().toString());
                    if (request.getUrl().toString().startsWith("http://")){
                        new AlertDialog.Builder(context)
                            .setTitle(R.string.title_open_link)
                            .setIcon(R.drawable.ic_warning) // Set the alert icon
                            .setMessage(context.getString(R.string.text_warning_link) + "\n\n" + context.getString(R.string.text_open_link, request.getUrl().toString()))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(
                                    android.R.string.ok,
                                    (dialogInterface, i) -> {
                                        try {
                                            startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                                        } catch (ActivityNotFoundException e) {
                                            Toast.makeText(context, R.string.no_app_installed, Toast.LENGTH_SHORT).show();
                                        }
                                    }
                            )
                            .create()
                            .show();
                    }
                    return true; //Deny URLs that aren't HTTPS
                }
                boolean allowed = false;
                for (String url : allowedDomains) {
                    if (request.getUrl().getHost().equals(url)) {
                        allowed = true;
                    }
                }
                for (String url : allowedDomainsStart) {
                    if (request.getUrl().getHost().startsWith(url)) {
                        allowed = true;
                    }
                }
                for (String url : allowedDomainsEnd) {
                    if (request.getUrl().getHost().endsWith(url)) {
                        allowed = true;
                    }
                }
                if (!allowed) {
                    Log.d(TAG, "[shouldOverrideUrlLoading][NOT ON ALLOWLIST] Blocked access to " + request.getUrl().getHost());
                    if (request.getUrl().toString().startsWith("https://")) {
                        new AlertDialog.Builder(context)
                            .setTitle(R.string.title_open_link)
                            .setMessage(context.getString(R.string.text_open_link, request.getUrl().toString()))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(
                                android.R.string.ok,
                                (dialogInterface, i) -> {
                                    try {
                                        startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                                    } catch (ActivityNotFoundException e) {
                                        Toast.makeText(context, R.string.no_app_installed, Toast.LENGTH_SHORT).show();
                                    }
                                }
                            )
                            .create()
                            .show();
                    }

                    return true; //Deny URLs not on ALLOWLIST
                }
                for (String url : blockedURLs) {
                    if (request.getUrl().toString().contains(url)) {
                        Log.d(TAG, "[shouldOverrideUrlLoading][ON DENYLIST] Blocked access to " + request.getUrl().toString());
                        return true; //Deny URLs on DENYLIST
                    }
                }
                return false;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                view.evaluateJavascript(GEO_SHIM, null);
                super.onPageStarted(view, url, favicon);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);

                //Save language if present
                saveSelectedLanguage(url);

                //Fallback in case the document-start / onPageStarted injection missed this document
                view.evaluateJavascript(GEO_SHIM, null);

                //Remove Banner
                view.evaluateJavascript(
                        "localStorage.setItem('installation-status', 'user-installed-manually');",
                        null);
            }
        });

        //Set more options
        mapsWebSettings = mapsWebView.getSettings();
        if(WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING) && Build.VERSION.SDK_INT >= 29) {
            boolean nightMode = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(mapsWebSettings, nightMode);
        }
        //Enable some WebView features
        mapsWebSettings.setJavaScriptEnabled(true);
        mapsWebSettings.setCacheMode(WebSettings.LOAD_DEFAULT);
        mapsWebSettings.setGeolocationEnabled(true);
        mapsWebSettings.setDomStorageEnabled(true);
        //Disable some WebView features
        mapsWebSettings.setAllowContentAccess(false);
        mapsWebSettings.setAllowFileAccess(false);
        mapsWebSettings.setBuiltInZoomControls(false);
        mapsWebSettings.setDatabaseEnabled(false);
        mapsWebSettings.setDisplayZoomControls(false);
        mapsWebSettings.setSaveFormData(false);
        //Change the User-Agent
        mapsWebSettings.setUserAgentString("Mozilla/5.0 (Linux; Unspecified Device) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36");

        mapsWebView.addJavascriptInterface(new GpsBridge(), "CartesWVGps");
        // Inject the shim before any page script runs (needs androidx.webkit >= 1.9.0).
        // onPageStarted() below stays as fallback; the shim installs itself only once.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(mapsWebView, GEO_SHIM,
                    Collections.singleton("https://cartes.app"));
        }

        //Load Google Maps
        mapsWebView.loadUrl(urlToLoad);
        FreeDroidWarn.showWarningOnUpgrade(this, BuildConfig.VERSION_CODE);
        if (GithubStar.shouldShowStarDialog(this)) GithubStar.starDialog(this, "https://github.com/selfes/cartesmaps");
    }

    @Override
    protected void onDestroy() {
        resetWebView(true);
        super.onDestroy();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        //Credit (CC BY-SA 3.0): https://stackoverflow.com/a/6077173
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_BACK:
                    if (mapsWebView.canGoBack() && !mapsWebView.getUrl().equals("about:blank")) {
                        mapsWebView.goBack();
                    } else {
                        finish();
                    }
                    return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void resetWebView(boolean exit) {
        if (CLEAR_WEBVIEW_DATA_ON_START) {
            mapsWebView.clearFormData();
            mapsWebView.clearHistory();
            mapsWebView.clearMatches();
            mapsWebView.clearSslPreferences();
            mapsWebView.clearCache(true);
            mapsCookieManager.removeSessionCookie();
            mapsCookieManager.removeAllCookie();
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
            WebStorage.getInstance().deleteAllData();
        }
        if (exit) {
            mapsCookieManager.flush();
            mapsWebView.loadUrl("about:blank");
            mapsWebView.removeAllViews();
            mapsWebSettings.setJavaScriptEnabled(false);
            mapsWebView.destroyDrawingCache();
            mapsWebView.destroy();
            mapsWebView = null;
        }
    }

    private static void initURLs() {
        //Allowed Domains
        allowedDomains.add("cartes.app");
        allowedDomains.add("stats.cartes.app");
        allowedDomains.add("serveur.cartes.app");
        allowedDomains.add("serveur2.cartes.app");
        allowedDomains.add("overpass.cartes.app");
        allowedDomains.add("query.wikidata.org");
        allowedDomains.add("api.panoramax.xyz");
        allowedDomains.add("commons.wikimedia.org");
        allowedDomains.add("www.openstreetmap.org");
        allowedDomains.add("thumb.wikimedia.org");
        allowedDomains.add("tiles.indoorequal.org");
        allowedDomains.add("panoramax.openstreetmap.fr");
    }

    private LocationListener getNewLocationListener() {
        return new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                offerFix(location);
            }

            @Deprecated
            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
                Log.d(TAG, "provider enabled: " + provider);
            }

            @Override
            public void onProviderDisabled(String provider) {
                Log.d(TAG, "provider disabled: " + provider);
            }
        };
    }

    private static final long FIX_SWITCH_WINDOW_MS = 2 * 60 * 1000;
    private static final long LAST_KNOWN_MAX_AGE_MS = 5 * 60 * 1000;
    private long lastKnownCheckMs = 0;
    private int fixCount = 0;

    // Several providers feed one fix. Rules from the Android docs ("Location strategies").
    private static boolean isBetterFix(Location n, Location cur) {
        if (cur == null) return true;
        long dt = n.getTime() - cur.getTime();
        if (dt > FIX_SWITCH_WINDOW_MS) return true;
        if (dt < -FIX_SWITCH_WINDOW_MS) return false;
        int dAcc = (int) (n.hasAccuracy() ? n.getAccuracy() : 9999) - (int) (cur.hasAccuracy() ? cur.getAccuracy() : 9999);
        boolean sameProvider = n.getProvider() != null && n.getProvider().equals(cur.getProvider());
        if (dAcc < 0) return true;                                  // more accurate
        if (dt > 0 && dAcc == 0) return true;                       // same accuracy, newer
        return dt > 0 && dAcc <= 200 && sameProvider;               // newer, not much worse, same source
    }

    private void offerFix(Location l) {
        if (l == null) return;
        synchronized (fixLock) {
            if (isBetterFix(l, lastFix)) {
                if (fixCount++ < 5 || fixCount % 60 == 0) {
                    Log.d(TAG, "fix #" + fixCount + " from " + l.getProvider() + " acc=" + l.getAccuracy());
                }
                lastFix = l;
            }
        }
    }

    // Some systems (ergo my own device :) ) don't start fixes for our own requests but do keep
    // a last known location, or fixes triggered by other apps. Look at it when we have nothing fresh.
    private void refreshFromLastKnown() {
        if (locationManager == null || !hasLocationPermission()) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastKnownCheckMs < 5000) return;
        lastKnownCheckMs = now;
        try {
            for (String provider : locationManager.getAllProviders()) {
                Location l = locationManager.getLastKnownLocation(provider);
                if (l != null && System.currentTimeMillis() - l.getTime() < LAST_KNOWN_MAX_AGE_MS) offerFix(l);
            }
        } catch (SecurityException | IllegalArgumentException e) {
            Log.d(TAG, "getLastKnownLocation failed: " + e);
        }
    }

    private void removeLocationListener() {
        if (locationListenerGPS != null) {
            locationManager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (locationListenerGPS != null) locationManager.removeUpdates(locationListenerGPS);
        }
        locationListenerGPS = null;
    }

    private void initShareLinkListener() {
        ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        AtomicReference<ClipboardManager.OnPrimaryClipChangedListener> listenerRef = new AtomicReference<>();

        ClipboardManager.OnPrimaryClipChangedListener listener = () -> {
            if (!clipboard.hasPrimaryClip()) return;

            ClipDescription description = clipboard.getPrimaryClipDescription();
            if (description == null || !description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)) return;

            try {
                CharSequence copiedText = clipboard.getPrimaryClip().getItemAt(0).getText();
                if (copiedText == null) return;

                Pattern p = Pattern.compile("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)"); //POI location is not after the @! It is !3d(lat)!4d(lon)
                Matcher m = p.matcher(copiedText);

                if (m.find()) {
                    String latlon = m.group(1) + "," + m.group(2);
                    String clipContent = "geo:" + latlon + "?q=" + latlon;
                    clipboard.removePrimaryClipChangedListener(listenerRef.get());
                    clipboard.setPrimaryClip(ClipData.newPlainText("Geo URI", clipContent));
                    Handler handler = new Handler(Looper.getMainLooper());
                    handler.postDelayed(() -> clipboard.addPrimaryClipChangedListener(listenerRef.get()),500);
                }
            } catch (Exception e) {
                Log.e(TAG, "Error processing clipboard", e);
            }
        };

        listenerRef.set(listener);
        clipboard.addPrimaryClipChangedListener(listener);
    }

    private void saveSelectedLanguage(String url) {
        if (url == null || url.isEmpty()) return;

        // Extract ?hl=XX or &hl=XX pattern (case-insensitive, optional = followed by 2-letter lang or full code)
        // e.g., ?hl=de, &HL=en-US, etc.
        Pattern p = Pattern.compile("[?&]hl=([a-zA-Z]{2,}(?:-[a-zA-Z]{2})?)");
        Matcher m = p.matcher(url);
        if (m.find()) {
            String lang = m.group(1).toLowerCase();
            SharedPreferences prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
            prefs.edit().putString(KEY_LANGUAGE, lang).apply();
        }
    }

    private String getSavedLanguage() {
        SharedPreferences prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
        return prefs.getString(KEY_LANGUAGE, null);
    }

    private boolean hasLocationPermission() {
        return !canUseLocation
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    // Must run on the UI thread. permissionRequestPending is already true when this is called.
    private void showLocationPermissionDialog() {
        new AlertDialog.Builder(context)
                .setTitle(R.string.title_location_permission)
                .setMessage(R.string.text_location_permission)
                .setCancelable(false)                // otherwise an outside tap would leave "pending" stuck
                .setNegativeButton(android.R.string.no, (d, i) -> {
                    permissionRequestPending = false;
                    resolveGeoCallbacks(false);
                })
                .setPositiveButton(android.R.string.ok, (d, i) ->
                        requestPermissions(new String[]{
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                                Manifest.permission.ACCESS_FINE_LOCATION}, 100))
                .create()
                .show();
    }

    // Answers the WebView's geolocation prompt(s). Denying makes the page stop its search (spinner off).
    private void resolveGeoCallbacks(boolean granted) {
        if (pendingGeoCallbacks.isEmpty()) return;
        List<GeolocationPermissions.Callback> cbs = new ArrayList<>(pendingGeoCallbacks);
        pendingGeoCallbacks.clear();
        if (!granted) saveLocateButton();
        for (GeolocationPermissions.Callback cb : cbs) cb.invoke(GEO_ORIGIN, granted, false);
        if (!granted) restoreLocateButtonSoon();
    }

    private void denyGeoCallback(GeolocationPermissions.Callback cb) {
        saveLocateButton();
        cb.invoke(GEO_ORIGIN, false, false);
        restoreLocateButtonSoon();
    }

    private void saveLocateButton() {
        if (mapsWebView != null) mapsWebView.evaluateJavascript(SAVE_LOCATE_BTN_JS, null);
    }

    private void restoreLocateButtonSoon() {
        if (mapsWebView == null) return;
        // the page receives the error asynchronously, so retry a few times
        for (int delay : new int[]{150, 600, 1500}) {
            mapsWebView.postDelayed(() -> {
                if (mapsWebView != null) mapsWebView.evaluateJavascript(RESTORE_LOCATE_BTN_JS, null);
            }, delay);
        }
    }

    private class GpsBridge {

        /** Called by the shim on every getCurrentPosition()/watchPosition(). */
        @JavascriptInterface
        public void requestStart() {
            boolean gesture = recentUserTouch();
            Log.d(TAG, "requestStart osPermission=" + hasLocationPermission() + " recentTouch=" + gesture);
            if (hasLocationPermission()) {
                if (gesture) {
                    runOnUiThread(() -> {
                        if (locationManager != null && !locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                            Toast.makeText(context, R.string.error_no_gps, Toast.LENGTH_LONG).show();
                        }
                    });
                }
                return;
            }
            if (!gesture) return;                    // page triggered this on its own: never prompt, getFix() answers "denied"
            if (permissionRequestPending) return;    // a dialog is already showing
            permissionRequestPending = true;         // set here, not on the UI thread, so two calls in one tap show one dialog
            runOnUiThread(MainActivity.this::showLocationPermissionDialog);
        }

        /** Never prompts. Returns "pending", "denied", null (no fix yet) or the fix as JSON. */
        @JavascriptInterface
        public String getFix() {
            if (!hasLocationPermission()) {
                return permissionRequestPending ? "pending" : "denied";
            }

            Location l;
            synchronized (fixLock) { l = lastFix; }
            if (l == null || System.currentTimeMillis() - l.getTime() > 30000) {
                refreshFromLastKnown();
                synchronized (fixLock) { l = lastFix; }
            }
            if (l == null) return null;
            try {
                JSONObject o = new JSONObject();
                o.put("lat", l.getLatitude());
                o.put("lon", l.getLongitude());
                o.put("acc", l.getAccuracy());
                if (l.hasAltitude()) o.put("alt", l.getAltitude()); else o.putOpt("alt", JSONObject.NULL);
                if (l.hasBearing())  o.put("head", l.getBearing()); else o.putOpt("head", JSONObject.NULL);
                if (l.hasSpeed())    o.put("speed", l.getSpeed()); else o.putOpt("speed", JSONObject.NULL);
                o.put("t", l.getTime());
                return o.toString();
            } catch (JSONException e) { return null; }
        }
    }

    private void registerLocationUpdates() {
        if (!canUseLocation || locationListenerGPS == null || locationManager == null) return;
        if (!hasLocationPermission()) return;
        boolean fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        List<String> providers;
        try {
            providers = locationManager.getAllProviders();
        } catch (SecurityException e) {
            return;
        }
        Log.d(TAG, "location providers: " + providers + " finePermission=" + fine);
        // Ask every provider the system offers (names differ between systems), including "passive"
        // which only receives fixes that other apps/services trigger.
        for (String provider : providers) {
            if (LocationManager.GPS_PROVIDER.equals(provider) && !fine) continue;
            long minTimeMs = LocationManager.GPS_PROVIDER.equals(provider) ? 1000 : 2000;
            try {
                locationManager.requestLocationUpdates(provider, minTimeMs, 0, locationListenerGPS, Looper.getMainLooper());
                Log.d(TAG, "listening on " + provider + " enabled=" + locationManager.isProviderEnabled(provider));
            } catch (SecurityException | IllegalArgumentException e) {
                Log.d(TAG, "cannot listen on " + provider + ": " + e);
            }
        }
        lastKnownCheckMs = 0;
        refreshFromLastKnown();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 100) {
            permissionRequestPending = false;        // getFix() now answers with a fix or "denied"
            boolean granted = hasLocationPermission();
            Log.d(TAG, "onRequestPermissionsResult granted=" + granted);
            if (granted) {
                registerLocationUpdates();           // don't wait for the next onResume
            }
            resolveGeoCallbacks(granted);
        }
    }
}
