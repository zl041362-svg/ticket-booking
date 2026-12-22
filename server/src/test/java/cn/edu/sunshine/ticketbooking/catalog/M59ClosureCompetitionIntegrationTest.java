package cn.edu.sunshine.ticketbooking.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Dedicated competition entry point, with actual InnoDB lock-wait observation before either transaction commits. */
@EnabledIfEnvironmentVariable(named="TICKET_M59_CLOSURE_ROUNDS",matches="1|5")
@Import(M58ClosureIntegrationTest.TimeConfiguration.class)
class M59ClosureCompetitionIntegrationTest extends M58ClosureIntegrationTest {
    static Stream<Arguments> rounds() {
        int count=Integer.parseInt(System.getenv("TICKET_M59_CLOSURE_ROUNDS"));
        return Stream.of("BOOK","PAY","REDEEM").flatMap(op->Stream.of(true,false).flatMap(tradeFirst->
                IntStream.rangeClosed(1,count).mapToObj(round->Arguments.of(op,tradeFirst,round))));
    }
    private record Action(String operation,String requestId,int status,String code,String orderNo,Instant started,Instant finished) {}
    private record Facts(String balance,List<Map<String,Object>> orders,List<Map<String,Object>> quotaEvents,
                         long payments,long tickets,long used,long redemptions) {}

    private Facts facts(String session) {
        return new Facts(fingerprint(session),db.sql("SELECT order_no,status,quantity,request_id,total_price_fen FROM ticket_orders WHERE session_code=? ORDER BY id").param(session).query().listOfRows(),
                db.sql("SELECT e.id,e.event_kind,e.capacity,e.reserved_count,e.sold_count FROM session_quota_events e JOIN visit_sessions s ON s.id=e.session_id WHERE s.code=? ORDER BY e.id").param(session).query().listOfRows(),
                count(session,"mock_payments"),count(session,"electronic_tickets"),db.sql("SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id=t.order_id WHERE o.session_code=? AND t.status='USED'").param(session).query(Long.class).single(),
                db.sql("SELECT COUNT(*) FROM ticket_redemptions r JOIN electronic_tickets t ON t.id=r.ticket_id JOIN ticket_orders o ON o.id=t.order_id WHERE o.session_code=?").param(session).query(Long.class).single());
    }
    private long count(String session,String table) {
        return db.sql("SELECT COUNT(*) FROM "+table+" x JOIN ticket_orders o ON o.id=x.order_id WHERE o.session_code=?").param(session).query(Long.class).single();
    }
    private void awaitControlWait(Future<?> waiter) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        do {
            if(waiter.isDone()) throw new AssertionError("contending request returned before the competing transaction committed");
            long waiting=db.sql("""
                SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l ON l.ENGINE=w.ENGINE AND l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
                WHERE l.OBJECT_SCHEMA=DATABASE() AND l.OBJECT_NAME='attraction_controls'
                """).query(Long.class).single();
            if(waiting>0)return;
            Thread.sleep(30);
        }while(System.nanoTime()<deadline);
        throw new AssertionError("no actual InnoDB control-row lock wait was observed");
    }
    private static Action action(String name,String request,int status,Callable<JsonNode> call) throws Exception {
        Instant started=Instant.now();var result=call.call();
        return new Action(name,request,status,result.path("code").asText(null),result.path("orderNo").asText(null),started,Instant.now());
    }

    @ParameterizedTest(name="{0} tradeFirst={1} round={2}")
    @MethodSource("rounds")
    void race(String operation,boolean tradeFirst,int round) throws Exception {
        Site site=site("RACE");String session=session(site,"S1",at(60),at(180),20,"FULL_REFUND_BEFORE_START");
        String order=null, ticket=null, checkerToken=null;
        if(!operation.equals("BOOK"))order=book(session,"pre",2,tourist);
        if(operation.equals("REDEEM")) {
            ticket=pay(order,"pre",2,tourist,200).path("tickets").get(0).path("ticketCode").asText();
            checkerToken=checker(site);clock.move(at(60).toInstant());
            assertThat(check(checkerToken,ticket,200).path("canConfirm").asBoolean()).isTrue();
        } else if(operation.equals("PAY"))assertThat(get("/orders/"+order,tourist,200).path("canPay").asBoolean()).isTrue();
        else assertThat(get("/sessions/"+session,null,200).path("canBook").asBoolean()).isTrue();
        final String orderNo=order,ticketCode=ticket,checker=checkerToken;
        var input=input(site,"TEMPORARY_CLOSURE",at(59),at(120));
        var command=command(preview(input),"pub");
        Facts before=facts(session);
        int expectedTrade=tradeFirst?(operation.equals("PAY")?200:201):409;
        int expectedPublish=tradeFirst?409:200;
        String tradeRequest=switch(operation){case "BOOK"->rid("comp-o");case "PAY"->rid("comp-p");default->rid("comp-r");};
        Callable<Action> trade=()->action(operation,tradeRequest,expectedTrade,()->switch(operation){
            case "BOOK"->post("/orders",tourist,bookBody(session,"comp",2),expectedTrade);
            case "PAY"->pay(orderNo,"comp",2,tourist,expectedTrade);
            default->redeem(checker,ticketCode,"comp-r",expectedTrade);
        });
        Callable<Action> publish=()->action("PUBLISH",rid("pub"),expectedPublish,()->post("/admin/closures",admin,command,expectedPublish));
        var first=tradeFirst?trade:publish;var second=tradeFirst?publish:trade;
        var ready=new CountDownLatch(1);var release=new CountDownLatch(1);
        var tx=new TransactionTemplate(manager);tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var pool=Executors.newFixedThreadPool(2);
        Future<Action> holder=pool.submit(()->tx.execute(status->{
            try { Action result=first.call();ready.countDown();if(!release.await(15,TimeUnit.SECONDS))throw new AssertionError("release timeout");return result; }
            catch(Exception e){throw new IllegalStateException(e);}
        }));
        Action firstResult,secondResult;
        try {
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();
            var waiter=pool.submit(second);
            awaitControlWait(waiter);
            release.countDown();firstResult=holder.get(15,TimeUnit.SECONDS);secondResult=waiter.get(15,TimeUnit.SECONDS);
        } finally {release.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(15,TimeUnit.SECONDS)).isTrue();}
        Action actualTrade=tradeFirst?firstResult:secondResult,actualPublish=tradeFirst?secondResult:firstResult;
        JsonNode announcement;
        if(tradeFirst) {
            assertThat(actualPublish.code()).isEqualTo("CLOSURE_PREVIEW_CHANGED");
            assertThat(list(site).size()).isZero();
            announcement=post("/admin/closures",admin,command(preview(input),"reconfirmed"),200).path("announcement");
        } else {
            assertThat(actualTrade.code()).isEqualTo("TEMPORARY_CLOSURE");
            announcement=list(site).get(0);
        }
        Facts after=facts(session);
        if(!tradeFirst)assertThat(after).isEqualTo(before);
        else switch(operation) {
            case "BOOK"->{assertThat(after.orders()).hasSize(1);assertThat(after.balance()).isEqualTo("20:2:0:18:2");assertThat(after.payments()).isZero();assertThat(after.tickets()).isZero();}
            case "PAY"->{assertThat(after.orders()).hasSize(1);assertThat(after.orders().get(0).get("status")).isEqualTo("PAID");assertThat(after.balance()).isEqualTo("20:0:2:18:3");assertThat(after.payments()).isEqualTo(1);assertThat(after.tickets()).isEqualTo(2);}
            case "REDEEM"->{assertThat(after.used()).isEqualTo(1);assertThat(after.redemptions()).isEqualTo(1);assertThat(after.balance()).isEqualTo(before.balance());assertThat(after.quotaEvents()).isEqualTo(before.quotaEvents());}
        }
        long closureId=Long.parseLong(id(announcement));
        assertThat(db.sql("SELECT COUNT(*) FROM closure_events WHERE closure_id=? AND event_kind='PUBLISHED'").param(closureId).query(Long.class).single()).isEqualTo(1);
        var snapshots=db.sql("SELECT order_no,published_status,published_quantity,published_used,published_unused FROM closure_impacted_orders WHERE closure_id=? ORDER BY order_id").param(closureId).query().listOfRows();
        assertThat(snapshots).hasSize(after.orders().size());
        for(int i=0;i<snapshots.size();i++) {
            assertThat(snapshots.get(i).get("order_no")).isEqualTo(after.orders().get(i).get("order_no"));
            assertThat(snapshots.get(i).get("published_status")).isEqualTo(after.orders().get(i).get("status"));
        }
        if(operation.equals("REDEEM"))assertThat(((Number)snapshots.get(0).get("published_used")).longValue()).isEqualTo(after.used());
        var fact=new LinkedHashMap<String,Object>();
        fact.put("scenario","CLOSURE_"+operation);fact.put("first",tradeFirst?"TRADE":"CLOSURE");fact.put("round",round);
        fact.put("sessionCode",session);fact.put("lockWaitObserved",true);fact.put("actions",List.of(actualTrade,actualPublish));
        fact.put("before",before);fact.put("after",after);fact.put("reconfirmed",tradeFirst);fact.put("announcementId",id(announcement));fact.put("snapshots",snapshots);
        System.out.println("M59 ROUND "+json.writeValueAsString(fact));
        System.out.printf("M59 PASS CLOSURE_%s %s %d%n",operation,tradeFirst?"TRADE":"CLOSURE",round);
    }
}
