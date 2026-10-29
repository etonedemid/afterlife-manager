package com.zettabridge.launcher;

import android.content.Intent;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Reads intent filters of an APK that is not installed (the MAIN/LAUNCHER activity, service
 * actions). PackageManager's archive parsing drops intent filters, so the binary manifest is
 * read through the public AssetManager.openXmlResourceParser, trying each asset cookie until
 * the package matches (cookie 1 is usually framework-res, whose manifest must be skipped).
 */
final class ManifestReader {
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final int MAX_COOKIES = 64;

    private ManifestReader() {}

    static String findLauncherActivity(Resources res, String packageName) {
        Result result = new Result();
        return forManifest(res, packageName, p -> scan(p, packageName, result)) ? result.launcher : null;
    }

    /** Service intent-filter actions -> service class, for implicit startService/bindService. */
    static Map<String, String> serviceActions(Resources res, String packageName) {
        Map<String, String> actions = new HashMap<>();
        forManifest(res, packageName, p -> {
            String service = null;
            for (int event = p.getEventType(); event != XmlPullParser.END_DOCUMENT; event = p.next()) {
                if (event == XmlPullParser.START_TAG) {
                    if (p.getName().equals("service")) {
                        service = resolve(packageName, p.getAttributeValue(ANDROID_NS, "name"));
                    } else if (service != null && p.getName().equals("action")) {
                        String action = p.getAttributeValue(ANDROID_NS, "name");
                        if (action != null) actions.putIfAbsent(action, service);
                    }
                } else if (event == XmlPullParser.END_TAG && p.getName().equals("service")) {
                    service = null;
                }
            }
            return true;
        });
        return actions;
    }

    private interface Scanner {
        /** False when this cookie's manifest is not the package's. */
        boolean scan(XmlResourceParser p) throws XmlPullParserException, IOException;
    }

    private static boolean forManifest(Resources res, String packageName, Scanner scanner) {
        AssetManager assets = res.getAssets();
        for (int cookie = 1; cookie <= MAX_COOKIES; cookie++) {
            XmlResourceParser parser;
            try {
                parser = assets.openXmlResourceParser(cookie, "AndroidManifest.xml");
            } catch (IOException | RuntimeException e) {
                continue;
            }
            try {
                if (isPackage(parser, packageName) && scanner.scan(parser)) return true;
            } catch (XmlPullParserException | IOException e) {
                // not a readable manifest for this cookie
            } finally {
                parser.close();
            }
        }
        return false;
    }

    /** Advances to the root element and checks its package. */
    private static boolean isPackage(XmlResourceParser p, String packageName) throws XmlPullParserException, IOException {
        int event;
        while ((event = p.next()) != XmlPullParser.END_DOCUMENT && event != XmlPullParser.START_TAG) {
            // skip to the root element
        }
        return event == XmlPullParser.START_TAG && p.getName().equals("manifest")
                && packageName.equals(p.getAttributeValue(null, "package"));
    }

    private static final class Result {
        String launcher;
    }

    private static boolean scan(XmlResourceParser p, String packageName, Result result)
            throws XmlPullParserException, IOException {
        String component = null;
        boolean inFilter = false;
        boolean main = false;
        boolean launcher = false;
        for (int event = p.getEventType(); event != XmlPullParser.END_DOCUMENT; event = p.next()) {
            if (event == XmlPullParser.START_TAG) {
                String tag = p.getName();
                if (tag.equals("activity")) {
                    component = resolve(packageName, p.getAttributeValue(ANDROID_NS, "name"));
                } else if (tag.equals("activity-alias")) {
                    component = resolve(packageName, p.getAttributeValue(ANDROID_NS, "targetActivity"));
                } else if (tag.equals("intent-filter") && component != null) {
                    inFilter = true;
                    main = false;
                    launcher = false;
                } else if (inFilter && tag.equals("action")) {
                    main |= Intent.ACTION_MAIN.equals(p.getAttributeValue(ANDROID_NS, "name"));
                } else if (inFilter && tag.equals("category")) {
                    launcher |= Intent.CATEGORY_LAUNCHER.equals(p.getAttributeValue(ANDROID_NS, "name"));
                }
            } else if (event == XmlPullParser.END_TAG) {
                String tag = p.getName();
                if (tag.equals("intent-filter") && inFilter) {
                    inFilter = false;
                    if (main && launcher) {
                        result.launcher = component;
                        return true;
                    }
                } else if (tag.equals("activity") || tag.equals("activity-alias")) {
                    component = null;
                }
            }
        }
        return true;
    }

    private static String resolve(String packageName, String name) {
        if (name == null) return null;
        if (name.startsWith(".")) return packageName + name;
        if (!name.contains(".")) return packageName + "." + name;
        return name;
    }
}
