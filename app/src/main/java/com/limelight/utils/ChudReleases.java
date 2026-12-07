package com.limelight.utils;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Locale;

/**
 * Pure helpers for reading artemis-chud's GitHub releases: no Android code, so plain unit tests
 * can run them.
 *
 * Releases are published as prereleases and are never marked "latest", so the updater reads the
 * release list instead of /releases/latest. Only non-draft releases tagged chud-v* count; branch
 * test builds (test-*) are never offered. Each release carries update.json (version code and the
 * APK name for each ABI) and SHA256SUMS.txt.
 */
public final class ChudReleases {
    public static final String REPO = "jinnbuttcheeks/artemis-chud";
    public static final String RELEASES_API = "https://api.github.com/repos/" + REPO + "/releases?per_page=30";
    public static final String DOWNLOAD_PREFIX = "https://github.com/" + REPO + "/releases/download/";
    public static final String TAG_PREFIX = "chud-v";
    public static final String UPDATE_JSON = "update.json";
    public static final String CHECKSUMS = "SHA256SUMS.txt";

    private ChudReleases() {
    }

    /** The newest non-draft chud-v* release that has update.json and SHA256SUMS.txt. */
    public static final class Candidate {
        public final String tag;
        public final String notes;
        public final String htmlUrl;
        public final String updateJsonUrl;
        public final String checksumsUrl;
        public final JsonArray assets;

        Candidate(String tag, String notes, String htmlUrl, String updateJsonUrl, String checksumsUrl, JsonArray assets) {
            this.tag = tag;
            this.notes = notes;
            this.htmlUrl = htmlUrl;
            this.updateJsonUrl = updateJsonUrl;
            this.checksumsUrl = checksumsUrl;
            this.assets = assets;
        }

        /** Download URL of the named asset, only when it is served from this repo's releases. */
        public String assetUrl(String name) {
            for (JsonElement element : assets) {
                JsonObject asset = element.getAsJsonObject();
                if (name.equals(string(asset, "name"))) {
                    String url = string(asset, "browser_download_url");
                    return isOurs(url) ? url : null;
                }
            }
            return null;
        }

        public long assetSize(String name) {
            for (JsonElement element : assets) {
                JsonObject asset = element.getAsJsonObject();
                if (name.equals(string(asset, "name")) && asset.has("size") && !asset.get("size").isJsonNull()) {
                    return asset.get("size").getAsLong();
                }
            }
            return -1;
        }
    }

    /** What update.json says about a release, with the APK picked for this device. */
    public static final class Update {
        public final long versionCode;
        public final String versionName;
        public final String abi;
        public final String apkName;

        Update(long versionCode, String versionName, String abi, String apkName) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.abi = abi;
            this.apkName = apkName;
        }
    }

    public static boolean isOurs(String url) {
        return url != null && url.startsWith(DOWNLOAD_PREFIX) && !url.contains("..");
    }

    /** Picks the newest usable release from the GitHub API's release list (newest first). */
    public static Candidate pickRelease(String releasesJson) {
        JsonElement root = JsonParser.parseString(releasesJson);
        if (!root.isJsonArray()) {
            return null;
        }
        for (JsonElement element : root.getAsJsonArray()) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject release = element.getAsJsonObject();
            if (bool(release, "draft")) {
                continue;
            }
            String tag = string(release, "tag_name");
            if (tag == null || !tag.startsWith(TAG_PREFIX)) {
                continue;
            }
            JsonArray assets = release.has("assets") && release.get("assets").isJsonArray()
                    ? release.getAsJsonArray("assets") : new JsonArray();
            Candidate candidate = new Candidate(tag, nonNull(string(release, "body")).trim(),
                    string(release, "html_url"), null, null, assets);
            String updateJson = candidate.assetUrl(UPDATE_JSON);
            String sums = candidate.assetUrl(CHECKSUMS);
            if (updateJson == null || sums == null) {
                continue;
            }
            return new Candidate(tag, candidate.notes, candidate.htmlUrl, updateJson, sums, assets);
        }
        return null;
    }

    /**
     * Reads update.json and picks the APK for the first ABI in {@code supportedAbis} that it has.
     * Returns null when update.json is unreadable or has no APK for this device.
     */
    public static Update readUpdate(String updateJson, String[] supportedAbis) {
        JsonElement root = JsonParser.parseString(updateJson);
        if (!root.isJsonObject()) {
            return null;
        }
        JsonObject info = root.getAsJsonObject();
        if (!info.has("versionCode") || !info.has("apks") || !info.get("apks").isJsonObject()) {
            return null;
        }
        long versionCode = info.get("versionCode").getAsLong();
        String versionName = nonNull(string(info, "versionName"));
        JsonObject apks = info.getAsJsonObject("apks");
        for (String abi : supportedAbis) {
            if (abi != null && apks.has(abi) && apks.get(abi).isJsonPrimitive()) {
                return new Update(versionCode, versionName, abi, apks.get(abi).getAsString());
            }
        }
        return null;
    }

    /** Reads sha256sum output ("hex  name" or "hex *name") and returns the lowercase hash for fileName. */
    public static String checksumFor(String sums, String fileName) {
        for (String line : sums.split("\\r?\\n")) {
            String trimmed = line.trim();
            int space = trimmed.indexOf(' ');
            if (space != 64) {
                continue;
            }
            String hash = trimmed.substring(0, 64);
            String name = trimmed.substring(64).trim();
            if (name.startsWith("*")) {
                name = name.substring(1);
            }
            if (hash.matches("[0-9a-fA-F]{64}") && name.equals(fileName)) {
                return hash.toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    private static boolean bool(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && !value.isJsonNull() && value.getAsBoolean();
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
