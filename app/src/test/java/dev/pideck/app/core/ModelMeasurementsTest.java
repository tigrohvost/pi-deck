package dev.pideck.app.core;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.Assert.*;

public class ModelMeasurementsTest {
    private static ModelCatalog catalog() throws Exception {
        byte[] bytes = Files.readAllBytes(Paths.get("src/main/assets/models-v2.json"));
        return ModelCatalog.parse(new String(bytes, StandardCharsets.UTF_8));
    }

    @Test public void measuredProfileDoesNotCrossWindowsOrModelRevisions() throws Exception {
        ModelCatalog catalog = catalog();
        ModelSpec qwen = catalog.byId(TarkhFiles.ID).orElseThrow();
        ModelSpec large = catalog.withTarkhContext(32768).byId(TarkhFiles.ID).orElseThrow();
        ModelSpec other = catalog.byId("lfm3-1.7b-qad").orElseThrow();
        assertNotEquals(ModelMeasurements.key(qwen), ModelMeasurements.key(large));
        assertNotEquals(ModelMeasurements.key(qwen), ModelMeasurements.key(other));
        String saved = ModelMeasurements.encode(qwen, GenerationSpeed.exact(5.14, 484), 5039L);
        assertNull(ModelMeasurements.decode(other, saved));
        ModelMeasurements.Sample sample = ModelMeasurements.decode(qwen, saved);
        assertNotNull(sample);
        assertEquals(5.14, sample.speed().tokensPerSecond, .000001);
        assertEquals(484, sample.speed().outputTokens);
        assertEquals(5039L, sample.measuredAt());
        assertTrue(sample.summary(UiLanguage.RUSSIAN).contains("5,1 ток/с"));
        assertTrue(sample.summary(UiLanguage.ENGLISH).contains("5.1 tok/s"));
    }

    @Test public void estimatesMissingAndDamagedResultsCannotReplaceARealMeasurement() throws Exception {
        ModelSpec model = catalog().byId(TarkhFiles.ID).orElseThrow();
        assertNull(ModelMeasurements.encode(model, GenerationSpeed.fromStreaming(380, 5000), 1L));
        assertNull(ModelMeasurements.encode(model, null, 1L));
        assertNull(ModelMeasurements.decode(model, null));
        for (String invalid : new String[] {"", "NaN|1|12", "1.5|0|12", "-1|20|100",
                "bad|1|12", "5|1|0", "4|138|2|extra"}) {
            assertNull(ModelMeasurements.decode(model, model.sha256 + "|" + invalid));
        }
    }
}
