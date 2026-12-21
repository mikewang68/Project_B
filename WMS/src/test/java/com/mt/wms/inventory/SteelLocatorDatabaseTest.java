package com.mt.wms.inventory;

import com.mt.wms.fixture.LocalWarehouseDbFixture;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import static org.junit.jupiter.api.Assertions.*;

class SteelLocatorDatabaseTest extends LocalWarehouseDbFixture {
    @Autowired InventoryService inventory;

    @Test void aBatchCanSpanLocationsAndAPartialMoveOnlyMovesItsSelectedLabel() {
        var operator = counter();
        bind("WMS:inventory","FIX_REGION",false,"VIEW","EDIT","ADD");
        jdbc.sql("""
            INSERT INTO wms_location(company_id,warehouse_id,area_id,work_area_id,code,remark)
            SELECT company_id,warehouse_id,area_id,work_area_id,'STEEL-FIX-B','隔离测试'
            FROM wms_location WHERE code='STAGE'
            """).update();
        var start = inventory.adjust(new InventoryModels.AdjustmentRequest("T-STEEL-LOCATOR","STAGE",qty("2"),
                "STEEL-FIX-01","ZP",null,null,null,null,"steel-fixture-in","隔离测试"),operator,session).balance();
        inventory.createSerial(new InventoryModels.SerialRequest(start.id(),"STEEL-FIX-A",qty("1"),null,"USER"),operator,session);
        inventory.createSerial(new InventoryModels.SerialRequest(start.id(),"STEEL-FIX-B",qty("1"),null,"USER"),operator,session);
        assertThrows(IllegalArgumentException.class, () -> inventory.move(new InventoryModels.MoveRequest(
                start.id(),"STEEL-FIX-B",qty("1"),"steel-fixture-ambiguous",null),operator,session));
        String prefix = "IM" + LocalDate.now().format(DateTimeFormatter.ofPattern("yyMM")) + "-";
        jdbc.sql("""
            INSERT INTO inv_operation(company_id, warehouse_id, owner_id, operation_code, operation_type, operator_user_id)
            SELECT b.company_id,b.warehouse_id,b.owner_id,:code,'MOVE',:operator
            FROM inv_balance b WHERE b.id=:balanceId
            """).param("code", prefix + "001").param("operator", operator.userId()).param("balanceId",start.id()).update();
        var moved = inventory.move(new InventoryModels.MoveRequest(start.id(),"STEEL-FIX-B",qty("1"),"steel-fixture-move",null,
                List.of("STEEL-FIX-B")),operator,session);
        assertEquals(prefix + "002", moved.operationCode());
        assertEquals(2,inventory.batchLocations("STEEL-FIX-01",operator,session).size());
        var a = inventory.labelLocation("STEEL-FIX-A",operator,session).get(0);
        var b = inventory.labelLocation("STEEL-FIX-B",operator,session).get(0);
        assertEquals("STAGE",a.locationCode());
        assertEquals("STEEL-FIX-B",b.locationCode());
        assertEquals("STEEL-FIX-01",b.batchCode());
        assertEquals("IN_STOCK",b.status());
        bind("WMS:inventory","FIX_OTHER_REGION",true,"VIEW");
        assertTrue(inventory.batchLocations("STEEL-FIX-01",operator,session).isEmpty());
        assertTrue(inventory.labelLocation("STEEL-FIX-B",operator,session).isEmpty());
    }
}
