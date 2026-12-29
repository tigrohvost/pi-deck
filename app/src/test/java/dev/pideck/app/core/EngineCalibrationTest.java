package dev.pideck.app.core;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class EngineCalibrationTest {
    @Test public void candidatesNeverExceedAllowedCores() {
        var choices = EngineCalibration.options(false, 5, false);
        assertEquals(List.of(new EngineCalibration.Choice(5, "default"),
                new EngineCalibration.Choice(4, "default"), new EngineCalibration.Choice(2, "default")), choices);
        assertEquals(2, EngineCalibration.options(false, 4, false).size());
        assertEquals(1, EngineCalibration.options(false, 2, false).size());
    }

    @Test public void stableBaselineSurvivesNoiseAndImprovementIsApplied() {
        var choices = EngineCalibration.options(true, 5, true);
        assertEquals("cpu", choices.get(0).mode());
        assertEquals("auto", EngineCalibration.options(true, 5, false).get(0).mode());
        var first = new EngineCalibration.Sample(choices.get(0), 1000);
        assertEquals(choices.get(0), EngineCalibration.best(List.of(first, new EngineCalibration.Sample(choices.get(1),950))));
        assertEquals(choices.get(1), EngineCalibration.best(List.of(first, new EngineCalibration.Sample(choices.get(1),900))));
        assertThrows(IllegalArgumentException.class, () -> EngineCalibration.best(List.of(first)));
        assertThrows(IllegalArgumentException.class, () -> EngineCalibration.best(List.of(first,
                new EngineCalibration.Sample(choices.get(1),0))));
    }
}
