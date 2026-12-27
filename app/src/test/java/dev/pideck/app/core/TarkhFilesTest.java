package dev.pideck.app.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class TarkhFilesTest {
    private static JSONObject record() throws Exception {
        Path p = Path.of("src/main/assets/models-v2.json");
        if (!Files.exists(p)) p = Path.of("app/src/main/assets/models-v2.json");
        var list = new JSONObject(new String(Files.readAllBytes(p), java.nio.charset.StandardCharsets.UTF_8)).getJSONArray("models");
        for(int i=0;i<list.length();i++) {
            JSONObject v = list.getJSONObject(i);
            if (TarkhFiles.ID.equals(v.getString("id"))) return v;
        }
        throw new AssertionError("Model absent");
    }

    @Test public void importAcceptsEitherOrderAndNeedsBoth() throws Exception {
        assertEquals(0, TarkhFiles.modelIndex(TarkhFiles.WEIGHTS, TarkhFiles.PLE));
        assertEquals(1, TarkhFiles.modelIndex(TarkhFiles.PLE, TarkhFiles.WEIGHTS));
        assertThrows(IOException.class, () -> TarkhFiles.modelIndex(TarkhFiles.PLE, TarkhFiles.PLE));
        assertThrows(IOException.class, () -> TarkhFiles.modelIndex(TarkhFiles.WEIGHTS, -1));
    }

    @Test public void boundedCopyVerifiesDigestAndRejectsCorruption() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        TarkhFiles.verifiedCopy(new ByteArrayInputStream("abc".getBytes()),out,3,sha,0,n->{});
        assertEquals("abc",out.toString());
        for(String s:new String[]{"a","abcd","abcx","abd"}) {
            assertThrows(IOException.class, () -> TarkhFiles.verifiedCopy(
                    new ByteArrayInputStream(s.getBytes()),out,3,sha,0,n->{}));
        }
    }

    @Test public void profileCannotLaunchViaLlama() throws Exception {
        ModelSpec m = ModelSpec.fromJson(record());
        assertTrue(m.isTarkh());
        assertEquals(TarkhRuntime.LIBRARY,m.nativeServerLibraryName());
        assertEquals("tarkh-2.4.2",m.nativeRuntimeBuild());
        assertFalse(m.supportsSlotSnapshots());
        assertTrue(ModelCatalog.requiredStorageForPrivateInstall(m) > TarkhFiles.TOTAL);
        assertThrows(IllegalStateException.class, () -> m.llamaServerArguments("a",4,8080,"test"));
    }

    @Test public void pinnedPairCannotBeSubstituted() throws Exception {
        var m=record();
        m.getJSONObject("artifact").put("sha256","a".repeat(64));
        assertThrows(JSONException.class,()->ModelSpec.fromJson(m));
        var n=record();
        n.getJSONObject("runtime").put("serverFlavor","stock").put("minimumLlamaCppVersion","b13159");
        assertThrows(JSONException.class,()->ModelSpec.fromJson(n));
        var u=record();
        u.getJSONObject("runtime").getJSONArray("serverArgs").put("--no-spec");
        assertThrows(JSONException.class,()->ModelSpec.fromJson(u));
    }

    @Test public void successfulImportWritesPinnedHashAndSelectionInOneCommit() throws Exception {
        var values = new java.util.HashMap<String,String>();
        var committed = new java.util.concurrent.atomic.AtomicInteger();
        var loader = getClass().getClassLoader();
        Object editor = java.lang.reflect.Proxy.newProxyInstance(loader,
                new Class<?>[]{android.content.SharedPreferences.Editor.class}, (proxy,method,args)->{
                    if ("putString".equals(method.getName())) {
                        values.put((String)args[0],(String)args[1]);
                        return proxy;
                    }
                    if ("commit".equals(method.getName())) {
                        committed.incrementAndGet();
                        return true;
                    }
                    throw new AssertionError(method.getName());
                });
        var prefs=(android.content.SharedPreferences)java.lang.reflect.Proxy.newProxyInstance(loader,
                new Class<?>[]{android.content.SharedPreferences.class}, (proxy,method,args)->{
                    if ("edit".equals(method.getName())) return editor;
                    throw new AssertionError(method.getName());
                });
        assertTrue(DeckPreferences.commitTarkhSelection(prefs,ModelSpec.fromJson(record())));
        assertEquals(1,committed.get());
        assertEquals(2,values.size());
        assertTrue(values.containsValue(TarkhFiles.ID));
        assertEquals(TarkhFiles.MODEL_SHA,values.get("private_model_"+TarkhFiles.ID));
    }
}
