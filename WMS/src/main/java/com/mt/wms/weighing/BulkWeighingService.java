package com.mt.wms.weighing;

import com.mt.wms.weighing.BulkWeighing.Direction;
import com.mt.wms.weighing.BulkWeighing.OrderWeighing;
import com.mt.wms.weighing.BulkWeighing.Posting;
import com.mt.wms.weighing.BulkWeighing.Ticket;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiFunction;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BulkWeighingService {
    public static final String SIMULATED_SOURCE = "SIM-WORKBENCH-SCALE";
    private static final String SELECT = """
        SELECT t.source_code, t.ticket_no, t.vehicle_ref, t.measured_at, t.gross_kg, t.tare_kg,
               t.line_id, t.location_code, CAST((t.gross_kg - t.tare_kg) / 1000.0 AS NUMERIC(18,3)) AS net_tonnes,
               op.operation_code, t.confirmed_at
          FROM public.stock_weighing t JOIN public.inv_operation op ON op.id=t.operation_id
         WHERE t.company_id=:company AND t.warehouse_id=:warehouse AND t.owner_id=:owner
           AND t.direction=:direction AND t.order_id=:order
        """;
    private final JdbcClient jdbc;
    private final List<String> sources;

    public BulkWeighingService(JdbcClient jdbc, @Value("${wms.bulk-weighing.authorized-sources:}") String sources) {
        this.jdbc = jdbc;
        this.sources = Arrays.stream(sources.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                .distinct().sorted().toList();
        if (this.sources.stream().anyMatch(s -> !s.matches("[A-Za-z0-9_.-]{1,64}"))) {
            throw new IllegalArgumentException("散料计量来源编码配置无效");
        }
    }

    public OrderWeighing list(long company, long warehouse, long owner, Direction direction, long order) {
        return new OrderWeighing(sources, query(SELECT + " ORDER BY t.confirmed_at DESC,t.source_code,t.ticket_no",
                company, warehouse, owner, direction, order).query(Posting.class).list());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Posting confirm(long company, long warehouse, long owner, Direction direction, long order,
                           long user, Ticket input, BiFunction<BigDecimal, String, String> postStock) {
        if (SIMULATED_SOURCE.equals(input.sourceCode()))
            throw new IllegalArgumentException("模拟地磅磅单须从设备扫码确认");
        return confirm(company,warehouse,owner,direction,order,user,input,postStock,false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Posting confirmSimulatedInbound(long company, long warehouse, long owner, long order, long user,
                                          Ticket input, BiFunction<BigDecimal, String, String> postStock) {
        if (!SIMULATED_SOURCE.equals(input.sourceCode()))
            throw new IllegalArgumentException("模拟地磅计量来源无效");
        return confirm(company,warehouse,owner,Direction.INBOUND,order,user,input,postStock,true);
    }

    private Posting confirm(long company, long warehouse, long owner, Direction direction, long order,
                            long user, Ticket input, BiFunction<BigDecimal, String, String> postStock,
                            boolean simulated) {
        Ticket ticket = new Ticket(input.sourceCode(), input.ticketNo().strip(), input.vehicleRef().strip(),
                input.measuredAt().truncatedTo(ChronoUnit.MILLIS), input.grossKg(), input.tareKg(),
                input.lineId(), input.locationCode().strip());
        int grossKg=ticket.grossKg().intValueExact(), tareKg=ticket.tareKg().intValueExact();
        if (grossKg <= tareKg) throw new IllegalArgumentException("毛重必须大于皮重");
        BigDecimal net = BigDecimal.valueOf((long) grossKg - tareKg, 3);
        var prior = find(company, warehouse, owner, direction, order, ticket);
        if (prior.isPresent()) {
            Posting saved = prior.get();
            if (!saved.vehicleRef().equals(ticket.vehicleRef())
                    || !saved.measuredAt().toInstant().equals(ticket.measuredAt().toInstant())
                    || saved.grossKg() != grossKg || saved.tareKg() != tareKg
                    || saved.lineId() != ticket.lineId() || !saved.locationCode().equals(ticket.locationCode())) {
                throw new IllegalArgumentException("该磅单已过账，不能改用其他重量、车次、明细或库位");
            }
            return saved;
        }
        if (!simulated && !sources.contains(ticket.sourceCode())) throw new IllegalArgumentException("该计量来源尚未配置为可过账来源");
        String operation = postStock.apply(net, stockRequestKey(ticket, direction, order));
        try {
            int inserted = query("""
                INSERT INTO public.stock_weighing
                    (source_code,ticket_no,company_id,warehouse_id,owner_id,direction,order_id,line_id,
                     location_code,vehicle_ref,measured_at,gross_kg,tare_kg,operation_id,confirmed_by)
                SELECT :source,:ticket,:company,:warehouse,:owner,:direction,:order,:line,
                       :location,:vehicle,:measured,:gross,:tare,op.id,:user
                  FROM public.inv_operation op
                 WHERE op.company_id=:company AND op.warehouse_id=:warehouse AND op.owner_id=:owner
                   AND op.operation_code=:operation
                """, company, warehouse, owner, direction, order)
                    .param("source", ticket.sourceCode()).param("ticket", ticket.ticketNo())
                    .param("line", ticket.lineId()).param("location", ticket.locationCode())
                    .param("vehicle", ticket.vehicleRef()).param("measured", ticket.measuredAt())
                    .param("gross", grossKg).param("tare", tareKg)
                    .param("user", user).param("operation", operation).update();
            if (inserted != 1) throw new IllegalStateException("散料过账未生成对应库存流水");
        } catch (DuplicateKeyException duplicate) {
            throw new IllegalArgumentException("该来源的磅单号已过账，请核对原单据", duplicate);
        }
        return find(company, warehouse, owner, direction, order, ticket).orElseThrow();
    }

    public void requireTonneGood(long company, long owner, long goodId) {
        boolean tonne = jdbc.sql("""
            SELECT unit FROM public.wms_good
             WHERE id=:id AND company_id=:company AND owner_id=:owner AND status='ENABLED'
            """).param("id", goodId).param("company", company).param("owner", owner)
                .query(String.class).optional().map(unit -> List.of("吨", "t").contains(unit.strip().toLowerCase(Locale.ROOT)))
                .orElse(false);
        if (!tonne) throw new IllegalArgumentException("散料计量仅适用于以吨记账的有效货品");
    }

    public long requireLocation(long company, long warehouse, String code) {
        return jdbc.sql("""
            SELECT id FROM public.wms_location
             WHERE company_id=:company AND warehouse_id=:warehouse AND code=:code AND status='ENABLED'
            """).param("company", company).param("warehouse", warehouse).param("code", code).query(Long.class)
                .optional().orElseThrow(() -> new IllegalArgumentException("库位不存在或已停用"));
    }

    private Optional<Posting> find(long company, long warehouse, long owner, Direction direction,
                                   long order, Ticket ticket) {
        return query(SELECT + " AND t.source_code=:source AND t.ticket_no=:ticket",
                company, warehouse, owner, direction, order).param("source", ticket.sourceCode())
                .param("ticket", ticket.ticketNo()).query(Posting.class).optional();
    }

    private JdbcClient.StatementSpec query(String sql, long company, long warehouse, long owner,
                                           Direction direction, long order) {
        return jdbc.sql(sql).param("company", company).param("warehouse", warehouse).param("owner", owner)
                .param("direction", direction.name()).param("order", order);
    }

    private static String stockRequestKey(Ticket ticket, Direction direction, long order) {
        String identity = direction + "\n" + order + "\n" + ticket.sourceCode() + "\n" + ticket.ticketNo();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            return "WEIGH:" + HexFormat.of().formatHex(digest, 0, 24);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
