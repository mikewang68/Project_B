package com.mt.wms.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class TenantContextServiceTest {
    @Test
    void prefersDefaultOverSyntheticSimWarehouseWhenSessionHasNoSelection() {
        var sim = new AuthModels.TenantOption(2L, "SIM_LW_V21_SHEN_20261103", "沈铁权限联调演示库");
        var def = new AuthModels.TenantOption(1L, "default", "默认仓库");
        var lab = new AuthModels.TenantOption(3L, "LAB-01", "本机实验仓");

        assertEquals("default", TenantContextService.selected(List.of(sim, def), null).code());
        assertEquals("LAB-01", TenantContextService.selected(List.of(sim, lab), null).code());
        assertEquals("SIM_LW_V21_SHEN_20261103", TenantContextService.selected(List.of(sim, def), 2L).code());
    }
}
