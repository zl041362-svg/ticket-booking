package cn.edu.sunshine.ticketbooking.order;

import cn.edu.sunshine.ticketbooking.message.MessageScanner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.messages.scan-enabled=false","ticketing.close.scan-enabled=false","ticketing.refund.scan-enabled=false",
        "TICKET_ADMIN_USERNAME=m57_it_admin","TICKET_ADMIN_PASSWORD=Message-only-Admin-42"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named="TICKET_BOOKING_VERIFY_DB",matches="true")
class M57MessagesIntegrationTest {
    @TestConfiguration
    static class TimeConfiguration {
        @Bean @Primary TestClock messageTestClock() { return new TestClock(); }
    }
    static class TestClock extends Clock {
        final AtomicReference<Instant> value = new AtomicReference<>(Instant.now());
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(value.get(),zone); }
        public Instant instant() { return value.get(); }
        void advance(long seconds) { value.updateAndGet(t->t.plusSeconds(seconds)); }
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @Autowired TestClock clock;
    @Autowired MessageScanner scanner;
    @Autowired RefundExecutionService refunds;
    @Autowired RefundInjection refundInjection;
    @Autowired PlatformTransactionManager transactionManager;
    String suffix, user, token, other, admin;
    static final String ROOT="/api/v1";
    static final String PASSWORD="Message-tourist-42";

    @BeforeEach
    void prepare() throws Exception {
        assertThat(db.sql("SELECT DATABASE()").query(String.class).single()).isEqualTo("ticket_booking_test");
        clock.value.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        suffix=UUID.randomUUID().toString().substring(0,8).toUpperCase(Locale.ROOT);
        user="m57a"+suffix.toLowerCase(Locale.ROOT);
        token=register(user);
        other=register("m57b"+suffix.toLowerCase(Locale.ROOT));
        admin=login("/admin/auth/login","m57_it_admin","Message-only-Admin-42");
    }
    private JsonNode call(MockHttpServletRequestBuilder req,int expected) throws Exception {
        var result=mvc.perform(req).andExpect(status().is(expected)).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray());
    }
    private JsonNode postJson(String path,String auth,Map<String,?> body,int expected) throws Exception {
        var req=post(ROOT+path).contentType(APPLICATION_JSON).content(json.writeValueAsString(body));
        if(auth!=null) req.header("Authorization",auth);
        return call(req,expected);
    }
    private String login(String url,String username,String password) throws Exception {
        return "Bearer "+postJson(url,null,Map.of("username",username,"password",password),200).get("token").asText();
    }
    private String register(String username) throws Exception {
        postJson("/auth/register",null,Map.of("username",username,"password",PASSWORD),201);
        return login("/auth/login",username,PASSWORD);
    }
    private String rid(String name) { return "m57-"+suffix+"-"+name; }
    private LocalDateTime utc() { return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC); }
    private OffsetDateTime local(long minutes) { return clock.instant().plusSeconds(minutes*60).atOffset(ZoneOffset.ofHours(8)); }
    private record Sample(String code,String session,long siteId) {}
    private Sample sample(String label,long minutes) throws Exception {
        String code="M57-"+suffix+"-"+label, session=code+"-AM";
        postJson("/admin/attractions",admin,Map.of("requestId",rid(label+"a"),"code",code,"name","消息测试 "+label,
                "region","演示地区","description","消息联调夹具","openingHours","08:00-18:00",
                "notice","隔离测试","refundRule","场次开始前且整单未核销，可申请整单退票。"),201);
        postJson("/admin/sessions",admin,Map.of("requestId",rid(label+"s"),"sessionCode",session,"attractionCode",code,
                "startsAt",local(minutes).toString(),"endsAt",local(minutes+90).toString(),
                "salesCutoffAt",local(5).toString(),"capacity",20,"reason","消息测试"),201);
        postJson("/admin/sessions/"+session+"/ticket-types",admin,Map.of("requestId",rid(label+"t"),"code","ADULT",
                "name","普通票","unitPriceFen",8000,"refundPolicyCode","FULL_REFUND_BEFORE_START"),201);
        return new Sample(code,session,db.sql("SELECT id FROM attractions WHERE code=?").param(code).query(Long.class).single());
    }
    private String order(Sample sample,String label) throws Exception {
        return order(sample,label,token);
    }
    private String order(Sample sample,String label,String auth) throws Exception {
        return postJson("/orders",auth,Map.of("requestId",rid(label+"o"),"sessionCode",sample.session(),
                "ticketTypeCode","ADULT","quantity",2),201).get("orderNo").asText();
    }
    private void pay(String order,String label) throws Exception {
        pay(order,label,token);
    }
    private void pay(String order,String label,String auth) throws Exception {
        postJson("/orders/"+order+"/mock-payment",auth,Map.of("requestId",rid(label+"p"),"amountFen",16000),200);
    }
    private JsonNode list(String auth,String query) throws Exception {
        return call(get(ROOT+"/me/messages"+query).header("Authorization",auth),200);
    }
    private long count(String no,String type) {
        return db.sql("""
                SELECT COUNT(*) FROM visitor_messages m JOIN ticket_orders o ON o.id=m.order_id
                WHERE o.order_no=? AND m.message_type=?
                """).params(no,type).query(Long.class).single();
    }
    private long orderId(String no) { return db.sql("SELECT id FROM ticket_orders WHERE order_no=?").param(no).query(Long.class).single(); }
    private void assertType(String no,String type,long expected) { assertThat(count(no,type)).isEqualTo(expected); }

    @Test
    void committedPaymentsPaginationAndCrossSessionRead() throws Exception {
        var site=sample("PAGE",180);
        String first=order(site,"first"), second=order(site,"second");
        pay(first,"first"); pay(second,"second"); pay(second,"second"); // real payment replay
        scanner.scanOnce(); scanner.scanOnce();
        assertType(first,"PAYMENT_SUCCEEDED",1); assertType(second,"PAYMENT_SUCCEEDED",1);
        assertThat(db.sql("""
                SELECT COUNT(*) FROM visitor_messages m JOIN mock_payments p ON p.order_id=m.order_id
                WHERE m.account_id=(SELECT id FROM accounts WHERE username=?) AND m.source_key=p.payment_no
                """).param(user).query(Long.class).single()).isEqualTo(2);
        var page=list(token,"?limit=1");
        assertThat(page.path("unreadCount").asInt()).isEqualTo(2);
        assertThat(page.path("items").size()).isEqualTo(1);
        String id=page.path("items").get(0).path("id").asText(), cursor=page.path("nextCursor").asText();
        var next=list(token,"?limit=1&cursor="+cursor);
        assertThat(next.path("items").get(0).path("id").asText()).isNotEqualTo(id);
        String same=login("/auth/login",user,PASSWORD);
        String readAt=call(put(ROOT+"/me/messages/"+id+"/read").header("Authorization",same),200).path("readAt").asText();
        clock.advance(5);
        assertThat(call(put(ROOT+"/me/messages/"+id+"/read").header("Authorization",token),200).path("readAt").asText()).isEqualTo(readAt);
        assertThat(list(token,"").path("unreadCount").asInt()).isEqualTo(1);
        call(get(ROOT+"/me/messages/"+id).header("Authorization",other),404);
        call(put(ROOT+"/me/messages/"+id+"/read").header("Authorization",other),404);
        call(get(ROOT+"/me/messages").header("Authorization",admin),403);
        call(get(ROOT+"/me/messages"),401);
        assertThat(list(other,"").path("items").size()).isZero();
    }

    @Test
    void lateCommitIsDiscoveredAndRolledBackPaymentIsInvisible() throws Exception {
        String a=order(sample("LATEA",180),"latea"), b=order(sample("LATEB",180),"lateb",other);
        String rolled=order(sample("ROLLED",180),"rolled");
        var tx=new TransactionTemplate(transactionManager);
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        var ready=new CountDownLatch(1);var release=new CountDownLatch(1);
        var pool=Executors.newSingleThreadExecutor();
        Future<?> delayed=pool.submit(()->tx.executeWithoutResult(s->{
            try { pay(a,"latea"); ready.countDown(); if(!release.await(15,TimeUnit.SECONDS)) throw new AssertionError("release timeout"); }
            catch(Exception e){throw new IllegalStateException(e);}
        }));
        try {
            assertThat(ready.await(15,TimeUnit.SECONDS)).isTrue();
            pay(b,"lateb",other); scanner.scanOnce();
            assertType(a,"PAYMENT_SUCCEEDED",0); assertType(b,"PAYMENT_SUCCEEDED",1);
        } finally { release.countDown(); delayed.get(15,TimeUnit.SECONDS); pool.shutdownNow(); }
        scanner.scanOnce();assertType(a,"PAYMENT_SUCCEEDED",1);
        tx.executeWithoutResult(s->{
            try {pay(rolled,"rolled");s.setRollbackOnly();}catch(Exception e){throw new IllegalStateException(e);}
        });
        scanner.scanOnce();assertType(rolled,"PAYMENT_SUCCEEDED",0);
    }

    private String refund(String no,String label) throws Exception {
        return postJson("/orders/"+no+"/refund-applications",token,Map.of("requestId",rid(label+"apply"),"reason","消息测试"),201)
                .get("refundNo").asText();
    }
    private void review(String no,String label,boolean approval) throws Exception {
        postJson("/admin/refund-applications/"+no+(approval?"/approval":"/rejection"),admin,
                Map.of("requestId",rid(label+"review"),"reason","演示处理"),approval?202:200);
    }
    private long refundId(String no) {
        return db.sql("SELECT id FROM refund_requests WHERE refund_no=?").param(no).query(Long.class).single();
    }
    @Test
    void refundOutcomeMessagesOnlyAfterFinalFacts() throws Exception {
        var site=sample("REF",180);
        String a=order(site,"reject"),b=order(site,"success"),c=order(site,"fail");
        pay(a,"reject");pay(b,"success");pay(c,"fail");
        String rejected=refund(a,"reject"),success=refund(b,"success"),failed=refund(c,"fail");
        review(rejected,"reject",false);review(success,"success",true);review(failed,"fail",true);
        scanner.scanOnce();
        assertType(a,"REFUND_REJECTED",1);assertType(b,"REFUND_SUCCEEDED",0);assertType(c,"REFUND_FAILED_RESTORED",0);
        refunds.execute(refundId(success));
        refundInjection.setModeForTest(RefundInjection.Mode.CHANNEL_FAIL);
        try {
            try { refunds.execute(refundId(failed)); throw new AssertionError("expected channel failure"); }
            catch (RefundInjection.RefundChannelFailure e) { refunds.compensate(refundId(failed)); }
        } finally { refundInjection.resetForTest(); }
        scanner.scanOnce();scanner.scanOnce();
        assertType(b,"REFUND_SUCCEEDED",1);assertType(c,"REFUND_FAILED_RESTORED",1);
    }

    private long publish(Sample site,LocalDateTime from,LocalDateTime to,long version,String label) {
        db.sql("""
                INSERT INTO attraction_closures(attraction_id,kind,starts_at,ends_at,published_at_utc,reason,notice,version)
                VALUES (?,'TEMPORARY_CLOSURE',?,?,?,'演示闭园','演示',?)
                """).params(site.siteId(),from,to,utc(),version).update();
        long id=db.sql("SELECT id FROM attraction_closures WHERE attraction_id=? AND version=?")
                .params(site.siteId(),version).query(Long.class).single();
        event(id,"PUBLISHED",label);
        return id;
    }
    private void event(long id,String type,String label) {
        db.sql("""
                INSERT INTO closure_events(closure_id,event_kind,actor_ref,request_id,occurred_at_utc,snapshot)
                VALUES (?,?,'TEST',?,?,'{}')
                """).params(id,type,rid(label),utc()).update();
    }
    private void reopen(long id,String label) {
        db.sql("UPDATE attraction_closures SET reopened_at_utc=? WHERE id=?").params(utc(),id).update();
        event(id,"REOPENED",label);
    }
    @Test
    void reminderWindowRestrictionsAndOverlapRecovery() throws Exception {
        var partial=sample("PART",60);var full=sample("FULL",60);var frozen=sample("FROZEN",60);
        var unused=sample("USED",60);var far=sample("FAR",121);
        String p1=order(partial,"part1"),p2=order(partial,"part2"),f=order(full,"full"),fr=order(frozen,"frozen"),
                u=order(unused,"used"),outside=order(far,"far");
        pay(p1,"part1");pay(p2,"part2");pay(f,"full");pay(fr,"frozen");pay(u,"used");pay(outside,"far");
        refund(fr,"frozen");
        db.sql("UPDATE electronic_tickets SET status='VOID' WHERE order_id=?").param(orderId(u)).update();
        var start=local(60).toLocalDateTime();
        long all=publish(full,start,start.plusMinutes(90),1,"fullpub");
        long one=publish(partial,start.plusMinutes(5),start.plusMinutes(25),1,"partpub1");
        long two=publish(partial,start.plusMinutes(15),start.plusMinutes(40),2,"partpub2");
        scanner.scanOnce();scanner.scanOnce();
        assertType(p1,"ENTRY_REMINDER",1);assertType(p2,"ENTRY_REMINDER",1);
        assertType(p1,"CLOSURE",2);assertType(p2,"CLOSURE",2);
        assertType(f,"ENTRY_REMINDER",0);assertType(fr,"ENTRY_REMINDER",0);assertType(u,"ENTRY_REMINDER",0);
        assertType(outside,"ENTRY_REMINDER",0);
        assertThat(db.sql("""
                SELECT content FROM visitor_messages WHERE order_id=? AND message_type='ENTRY_REMINDER'
                """).param(orderId(p1)).query(String.class).single()).contains("临时闭园限制时段");
        clock.advance(60);reopen(one,"partrel1");scanner.scanOnce();
        assertType(p1,"RECOVERY",0);assertType(p2,"RECOVERY",0);
        clock.advance(31);reopen(two,"partrel2");reopen(all,"fullrel");scanner.scanOnce();scanner.scanOnce();
        assertType(p1,"RECOVERY",1);assertType(p2,"RECOVERY",1);assertType(f,"ENTRY_REMINDER",1);
        assertType(outside,"ENTRY_REMINDER",1);
        assertType(fr,"ENTRY_REMINDER",0);assertType(u,"ENTRY_REMINDER",0);
    }

    @Test
    void failedDeliveryRetriesWithoutChangingPaidOrder() throws Exception {
        String no=order(sample("RETRY",180),"retry");pay(no,"retry");
        long id=orderId(no);
        String trigger="m57_fail_message_"+suffix;
        db.sql("CREATE TRIGGER "+trigger+" BEFORE INSERT ON visitor_messages FOR EACH ROW "+
                "BEGIN IF NEW.order_id="+id+" THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='M57 injected'; END IF; END").update();
        try {
            scanner.scanOnce();
            assertType(no,"PAYMENT_SUCCEEDED",0);
            assertThat(db.sql("SELECT attempts FROM visitor_message_tasks WHERE order_id=?").param(id).query(Integer.class).single()).isEqualTo(1);
            assertThat(db.sql("SELECT status FROM ticket_orders WHERE id=?").param(id).query(String.class).single()).isEqualTo("PAID");
        } finally { db.sql("DROP TRIGGER "+trigger).update(); }
        clock.advance(31);scanner.scanOnce();scanner.scanOnce();
        assertType(no,"PAYMENT_SUCCEEDED",1);
    }

    @Test
    void obsoleteClosureAndExpiredReminderAreSkippedAndNaturalEndRecovers() throws Exception {
        var stale=sample("STALE",60);
        var natural=sample("NATURAL",60);
        String a=order(stale,"stale"), b=order(natural,"natural");
        pay(a,"stale");pay(b,"natural");
        var start=local(60).toLocalDateTime();
        long old=publish(stale,start,start.plusMinutes(40),1,"stalepub");
        long ended=publish(natural,start.plusMinutes(10),start.plusMinutes(15),1,"naturalpub");
        // Independent event tables can allocate the same numeric identifier.
        long transition=db.sql("SELECT id FROM order_state_transitions WHERE order_id=? AND event_kind='PAYMENT_SUCCEEDED'")
                .param(orderId(b)).query(Long.class).single();
        db.sql("UPDATE closure_events SET id=? WHERE closure_id=? AND event_kind='PUBLISHED'")
                .params(transition,ended).update();
        clock.advance(1);reopen(old,"stalereopen");scanner.scanOnce();
        assertType(a,"CLOSURE",0);assertType(a,"RECOVERY",0);
        assertType(b,"CLOSURE",1);
        assertType(b,"PAYMENT_SUCCEEDED",1);
        assertThat(db.sql("SELECT COUNT(DISTINCT source_type) FROM visitor_message_tasks WHERE order_id=? AND source_id=? AND state='SENT'")
                .params(orderId(b),transition).query(Long.class).single()).isEqualTo(2);
        var expired=sample("EXPIRED",60);
        String c=order(expired,"expired");pay(c,"expired");
        clock.advance(76*60);event(ended,"ENDED","naturalend");scanner.scanOnce();scanner.scanOnce();
        assertType(b,"RECOVERY",1);assertType(c,"ENTRY_REMINDER",0);
    }
}
