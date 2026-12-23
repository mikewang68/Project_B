package com.mt.wms.stockin;

import static org.junit.jupiter.api.Assertions.*;

import com.mt.wms.fixture.LocalWarehouseDbFixture;
import com.mt.wms.weighing.BulkWeighing.Ticket;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class BulkWeighingInboundDatabaseTest extends LocalWarehouseDbFixture {
    @Autowired StockinService stockin;

    @Test void oneTicketPostsOnceAndACrossOrderReuseRollsBackTheEntireReceipt() {
        var user=counter();
        bind("WMS:stockin","FIX_REGION",false,"VIEW","ADD","EDIT");
        var first=create("bulk-in-1");
        var second=create("bulk-in-2");
        var measured=OffsetDateTime.parse("2026-01-01T10:03:00+08:00");
        var firstLine=first.lines().get(0).id();
        var ticket=new Ticket("FIX-SCALE","IN-001","FIX-VEHICLE",measured,qty("30125"),qty("10000"),firstLine,"STAGE");
        assertThrows(IllegalArgumentException.class,()->stockin.receiveWeighed(first.id(),
                new Ticket("UNLISTED","IN-001","FIX-VEHICLE",measured,qty("30125"),qty("10000"),firstLine,"STAGE"),
                user,session));
        var result=stockin.receiveWeighed(first.id(),ticket,user,session);
        assertEquals(qty("20.125"),result.netTonnes());
        assertEquals(qty("20.125"),available("T-IN"));
        assertEquals(result,stockin.receiveWeighed(first.id(),ticket,user,session));
        assertThrows(IllegalArgumentException.class,()->stockin.receiveWeighed(first.id(),
                new Ticket("FIX-SCALE","IN-001","FIX-VEHICLE",measured,qty("30126"),qty("10000"),firstLine,"STAGE"),
                user,session));
        var reused=new Ticket("FIX-SCALE","IN-001","FIX-VEHICLE",measured,qty("30125"),qty("10000"),
                second.lines().get(0).id(),"STAGE");
        assertThrows(IllegalArgumentException.class,()->stockin.receiveWeighed(second.id(),reused,user,session));
        assertEquals(0,stockin.detail(second.id(),user,session).receivedQty().signum());
        assertEquals(qty("20.125"),available("T-IN"));
        assertEquals(List.of(result),stockin.weighing(first.id(),user,session).postings());
        bind("WMS:stockin","FIX_OTHER_REGION",false,"VIEW","EDIT");
        assertThrows(IllegalArgumentException.class,()->stockin.weighing(first.id(),user,session));
    }

    private StockinModels.OrderDetail create(String key) {
        var line=new StockinModels.LineRequest("T-IN",qty("25"),"STAGE",null,null,null,null,null,null,null);
        var order=new StockinModels.CreateRequest("NORMAL","CUSTOM",null,null,null,null,null,key,List.of(line));
        return stockin.create(order,counter(),session);
    }
}
