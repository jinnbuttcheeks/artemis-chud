package com.limelight.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class ChudReleasesTest {
    private static final String DL = ChudReleases.DOWNLOAD_PREFIX;

    private static String asset(String tag, String name) {
        return "{\"name\":\"" + name + "\",\"size\":123,\"browser_download_url\":\"" + DL + tag + "/" + name + "\"}";
    }

    private static String release(String tag, boolean draft, boolean prerelease, String... assets) {
        return "{\"tag_name\":\"" + tag + "\",\"draft\":" + draft + ",\"prerelease\":" + prerelease
                + ",\"body\":\"notes for " + tag + "\",\"html_url\":\"https://github.com/x\",\"assets\":["
                + String.join(",", assets) + "]}";
    }

    @Test
    public void picksNewestChudTagSkippingDraftsTestBuildsAndIncompleteReleases() {
        String json = "["
                + release("chud-v0.4", true, true, asset("chud-v0.4", "update.json"), asset("chud-v0.4", "SHA256SUMS.txt"))
                + "," + release("test-chud-latency-1-abcdef0", false, true,
                        asset("test-chud-latency-1-abcdef0", "update.json"), asset("test-chud-latency-1-abcdef0", "SHA256SUMS.txt"))
                + "," + release("chud-v0.3", false, true, asset("chud-v0.3", "SHA256SUMS.txt"))
                + "," + release("chud-v0.2", false, true, asset("chud-v0.2", "update.json"), asset("chud-v0.2", "SHA256SUMS.txt"))
                + "]";
        ChudReleases.Candidate picked = ChudReleases.pickRelease(json);
        assertEquals("chud-v0.2", picked.tag);
        assertEquals("notes for chud-v0.2", picked.notes);
        assertEquals(DL + "chud-v0.2/update.json", picked.updateJsonUrl);
        assertEquals(DL + "chud-v0.2/SHA256SUMS.txt", picked.checksumsUrl);
        assertEquals(123, picked.assetSize("update.json"));
    }

    @Test
    public void ignoresAssetsServedFromOtherRepos() {
        String foreign = "{\"name\":\"update.json\",\"browser_download_url\":\"https://github.com/someone/else/releases/download/chud-v0.2/update.json\"}";
        String json = "[" + release("chud-v0.2", false, true, foreign, asset("chud-v0.2", "SHA256SUMS.txt")) + "]";
        assertNull(ChudReleases.pickRelease(json));
        assertEquals(false, ChudReleases.isOurs(DL + "../../evil/x.apk"));
    }

    @Test
    public void readsUpdateJsonAndPicksFirstSupportedAbi() {
        String json = "{\"versionCode\":570012,\"versionName\":\"20.2.6-chud-v0.2\",\"tag\":\"chud-v0.2\","
                + "\"apks\":{\"armeabi-v7a\":\"a-v7.apk\",\"arm64-v8a\":\"a-arm64.apk\"}}";
        ChudReleases.Update update = ChudReleases.readUpdate(json, new String[]{"arm64-v8a", "armeabi-v7a", "armeabi"});
        assertEquals(570012, update.versionCode);
        assertEquals("20.2.6-chud-v0.2", update.versionName);
        assertEquals("arm64-v8a", update.abi);
        assertEquals("a-arm64.apk", update.apkName);

        assertNull(ChudReleases.readUpdate(json, new String[]{"x86_64"}));
        assertNull(ChudReleases.readUpdate("{\"apks\":{}}", new String[]{"arm64-v8a"}));
    }

    @Test
    public void readsSha256sumOutput() {
        String hash = "C723FD17DCB46B7D6985A24DFB7EE15E477AB3120F03A9E50AC60D1DAAAE6C38";
        String sums = "0000000000000000000000000000000000000000000000000000000000000000  other.apk\r\n"
                + hash + " *app-arm64.apk\n";
        assertEquals(hash.toLowerCase(), ChudReleases.checksumFor(sums, "app-arm64.apk"));
        assertNull(ChudReleases.checksumFor(sums, "missing.apk"));
        assertNull(ChudReleases.checksumFor("nothex  app.apk", "app.apk"));
    }
}
