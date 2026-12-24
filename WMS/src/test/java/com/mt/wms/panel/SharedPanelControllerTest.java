package com.mt.wms.panel;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SharedPanelControllerTest {
    @Test
    void resolvesLiveSiloScenarioWithoutFabricatingFaultOrMissing() {
        assertEquals("UNBOUND", SharedPanelController.resolveScenario(true, null, null, null));
        assertEquals("UNBOUND", SharedPanelController.resolveScenario(true, false, false, "AVAILABLE"));
        assertEquals("IN", SharedPanelController.resolveScenario(true, true, false, "AVAILABLE"));
        assertEquals("OUT", SharedPanelController.resolveScenario(true, false, true, "AVAILABLE"));
        assertEquals("CONFLICT", SharedPanelController.resolveScenario(true, true, true, "AVAILABLE"));
        assertEquals("FAULT", SharedPanelController.resolveScenario(true, false, false, "FAULT"));
        assertEquals("STOP", SharedPanelController.resolveScenario(false, false, false, "AVAILABLE"));
    }

    @Test
    void infersMaterialHintsFromCanonicalLocationRemarks() {
        assertEquals("水泥", SharedPanelController.inferMaterialHint("A01 筒仓 (水泥 3000t)"));
        assertEquals("粉煤灰", SharedPanelController.inferMaterialHint("A05 筒仓 (粉煤灰 3000t)"));
        assertEquals("盘条", SharedPanelController.inferMaterialHint("钢筋库 03 跨 (盘螺/卷钢 32t桥吊)"));
        assertEquals("螺纹钢", SharedPanelController.inferMaterialHint("钢筋库 01 跨 (螺纹钢 20t桥吊)"));
        assertNull(SharedPanelController.inferMaterialHint(""));
    }

    @Test
    void normalizesSiloKgToTonsWhilePreservingBundleCounts() {
        assertEquals(new BigDecimal("1250.500"),
                SharedPanelController.normalizeLotQty(new BigDecimal("1250500"), "kg", true));
        assertEquals(new BigDecimal("20.125"),
                SharedPanelController.normalizeLotQty(new BigDecimal("20.125"), "t", true));
        assertEquals(new BigDecimal("12"),
                SharedPanelController.normalizeLotQty(new BigDecimal("12"), "捆", false));
    }
}
