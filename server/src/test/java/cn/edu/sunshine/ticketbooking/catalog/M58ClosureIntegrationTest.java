package cn.edu.sunshine.ticketbooking.catalog;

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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties={"spring.datasource.url=jdbc:mysql://127.0.0.1:3306/ticket_booking_test",
        "ticketing.messages.scan-enabled=false","ticketing.closures.scan-enabled=false",
        "ticketing.close.scan-enabled=false","ticketing.refund.scan-enabled=false",
        "TICKET_ADMIN_USERNAME=m58_it_admin","TICKET_ADMIN_PASSWORD=Closure-Admin-42"})
@AutoConfigureMockMvc
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named="TICKET_BOOKING_VERIFY_DB",matches="true")
class M58ClosureIntegrationTest {
    @TestConfiguration
    static class TimeConfiguration {
        @Bean @Primary TestClock closureClock(){return new TestClock();}
    }
    static class TestClock extends Clock {
        private final AtomicReference<Instant> value=new AtomicReference<>(Instant.now());
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return Clock.fixed(value.get(),zone);}
        public Instant instant(){return value.get();}
        void move(Instant time){value.set(time);}
    }
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @Autowired TestClock clock;
    @Autowired ClosureScanner closures;
    @Autowired MessageScanner messages;
    @Autowired PlatformTransactionManager manager;
    static final String ROOT="/api/v1", PASSWORD="Closure-Visitor-42";
    String suffix, admin, tourist, other;
    Instant base;
    @BeforeEach void prepare() throws Exception {
        assertThat(db.sql("SELECT DATABASE()").query(String.class).single()).isEqualTo("ticket_booking_test");
        base=Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(2);
        clock.move(base);
        suffix=UUID.randomUUID().toString().substring(0,8).toUpperCase(Locale.ROOT);
        admin=login("/admin/auth/login","m58_it_admin","Closure-Admin-42");
        tourist=register("m58a"+suffix.toLowerCase(Locale.ROOT));
        other=register("m58b"+suffix.toLowerCase(Locale.ROOT));
    }
    String rid(String tag){return "m58-"+suffix+"-"+tag;}
    OffsetDateTime at(long minutes){return base.plusSeconds(minutes*60).atOffset(ZoneOffset.ofHours(8));}
    JsonNode call(MockHttpServletRequestBuilder request,int expected) throws Exception {
        var response=mvc.perform(request).andExpect(status().is(expected)).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray());
    }
    JsonNode send(String method,String path,String auth,Object body,int expected) throws Exception {
        var request=switch(method){case "PUT"->MockMvcRequestBuilders.put(ROOT+path);case "GET"->MockMvcRequestBuilders.get(ROOT+path);default->MockMvcRequestBuilders.post(ROOT+path);};
        if(auth!=null)request.header("Authorization",auth);
        if(body!=null)request.contentType(APPLICATION_JSON).content(json.writeValueAsString(body));
        return call(request,expected);
    }
    JsonNode post(String path,String auth,Object body,int code)throws Exception{return send("POST",path,auth,body,code);}
    JsonNode get(String path,String auth,int code)throws Exception{return send("GET",path,auth,null,code);}
    String login(String path,String user,String password)throws Exception{return "Bearer "+post(path,null,Map.of("username",user,"password",password),200).path("token").asText();}
    String register(String user)throws Exception{post("/auth/register",null,Map.of("username",user,"password",PASSWORD),201);return login("/auth/login",user,PASSWORD);}
    record Site(String code,long id){}
    Site site(String label)throws Exception{
        String code="M58-"+suffix+"-"+label;
        post("/admin/attractions",admin,Map.of("requestId",rid(label+"-a"),"code",code,"name","闭园测试 "+label,
                "region","演示地区","description","隔离测试","openingHours","08:00-18:00","notice","演示","refundRule","场次开始前且整单未核销，可申请整单退票。"),201);
        return new Site(code,db.sql("SELECT id FROM attractions WHERE code=?").param(code).query(Long.class).single());
    }
    String session(Site site,String label,OffsetDateTime start,OffsetDateTime end,int capacity,String policy)throws Exception{
        String code=site.code()+"-"+label;
        post("/admin/sessions",admin,Map.of("requestId",rid(label+"-s"),"sessionCode",code,"attractionCode",site.code(),
                "startsAt",start.toString(),"endsAt",end.toString(),"salesCutoffAt",start.minusMinutes(5).toString(),
                "capacity",capacity,"reason","演示"),201);
        post("/admin/sessions/"+code+"/ticket-types",admin,Map.of("requestId",rid(label+"-t"),"code","ADULT","name","普通票",
                "unitPriceFen",1000,"refundPolicyCode",policy),201);
        return code;
    }
    Map<String,Object> bookBody(String session,String tag,int quantity){return Map.of("requestId",rid(tag+"-o"),"sessionCode",session,"ticketTypeCode","ADULT","quantity",quantity);}
    String book(String session,String tag,int quantity,String auth)throws Exception{return post("/orders",auth,bookBody(session,tag,quantity),201).path("orderNo").asText();}
    JsonNode pay(String order,String tag,int quantity,String auth,int status)throws Exception{return post("/orders/"+order+"/mock-payment",auth,Map.of("requestId",rid(tag+"-p"),"amountFen",quantity*1000),status);}
    String checker(Site site)throws Exception{
        String user="m58c"+suffix.toLowerCase(Locale.ROOT);
        post("/admin/checkers",admin,Map.of("requestId",rid("checker"),"username",user,"password",PASSWORD,"attractionCodes",List.of(site.code())),201);
        return login("/checker/auth/login",user,PASSWORD);
    }
    Map<String,Object> input(Site site,String kind,OffsetDateTime start,OffsetDateTime end){return Map.of("attractionCode",site.code(),"kind",kind,"startsAt",start.toString(),"endsAt",end.toString(),"reason","测试原因","notice","临时公告测试");}
    JsonNode preview(Map<String,Object> input)throws Exception{return post("/admin/closures/preview",admin,input,200);}
    Map<String,Object> command(JsonNode preview,String tag){return Map.of("requestId",rid(tag),"input",preview.path("input"),"version",preview.path("version").asLong(),"digest",preview.path("digest").asText());}
    JsonNode publish(Map<String,Object> input,String tag)throws Exception{return post("/admin/closures",admin,command(preview(input),tag),200).path("announcement");}
    String id(JsonNode announcement){return announcement.path("id").asText();}
    JsonNode list(Site site)throws Exception{return get("/admin/closures?attractionCode="+site.code(),admin,200);}
    JsonNode follow(String id,String order)throws Exception{
        var rows=get("/admin/closures/"+id+"/orders?limit=100",admin,200).path("items");
        for(var row:rows)if(order.equals(row.path("orderNo").asText()))return row;
        throw new AssertionError("missing follow-up "+order);
    }
    long messageCount(String order,String type){return db.sql("SELECT COUNT(*) FROM visitor_messages m JOIN ticket_orders o ON o.id=m.order_id WHERE o.order_no=? AND m.message_type=?").params(order,type).query(Long.class).single();}
    String fingerprint(String session){return db.sql("""
            SELECT CONCAT(capacity,':',reserved_count,':',sold_count,':',available_count,':',
              (SELECT COUNT(*) FROM session_quota_events e WHERE e.session_id=s.id)) FROM visit_sessions s WHERE code=?
            """).param(session).query(String.class).single();}
    JsonNode issuance(String order,String auth)throws Exception{return get("/orders/"+order+"/issuance",auth,200);}
    JsonNode check(String checker,String ticket,int expected)throws Exception{return post("/checker/redemptions/preview",checker,Map.of("ticketCode",ticket),expected);}
    JsonNode redeem(String checker,String ticket,String label,int expected)throws Exception{return post("/checker/redemptions/confirm",checker,Map.of("ticketCode",ticket,"requestId",rid(label)),expected);}

    @Test void previewVersionImpactReplayAuthorizationAndHandling()throws Exception{
        Site site=site("PREVIEW");String session=session(site,"S1",at(90),at(180),30,"FULL_REFUND_BEFORE_START");
        var body=input(site,"TEMPORARY_CLOSURE",at(90),at(100));
        post("/admin/closures/preview",null,body,401);post("/admin/closures/preview",tourist,body,403);
        String first=book(session,"first",2,tourist);pay(first,"first",2,tourist,200);
        var before=preview(body);assertThat(before.path("counts").path("paidUnused").asInt()).isEqualTo(1);
        assertThat(list(site).size()).isZero();
        String second=book(session,"second",1,other);
        var changed=post("/admin/closures",admin,command(before,"stale"),409);
        assertThat(changed.path("code").asText()).isEqualTo("CLOSURE_PREVIEW_CHANGED");
        assertThat(changed.path("latestPreview").path("counts").path("pendingPayment").asInt()).isEqualTo(1);
        assertThat(list(site).size()).isZero();
        var fresh=preview(body);var cmd=command(fresh,"published");String ledger=fingerprint(session);
        var result=post("/admin/closures",admin,cmd,200);String id=id(result.path("announcement"));
        assertThat(result.path("announcement").path("orderCount").asInt()).isEqualTo(2);
        assertThat(post("/admin/closures",admin,cmd,200).path("replayed").asBoolean()).isTrue();
        var mismatched=new LinkedHashMap<>(cmd);mismatched.put("version",42L);
        assertThat(post("/admin/closures",admin,mismatched,409).path("code").asText()).isEqualTo("REQUEST_CONFLICT");
        assertThat(fingerprint(session)).isEqualTo(ledger);
        assertThat(post("/orders",tourist,bookBody(session,"blocked",1),409).path("code").asText()).isEqualTo("TEMPORARY_CLOSURE");
        assertThat(pay(second,"blocked-payment",1,other,409).path("code").asText()).isEqualTo("TEMPORARY_CLOSURE");
        assertThat(get("/orders/"+second,other,200).path("canPay").asBoolean()).isFalse();
        assertThat(get("/orders/"+second,other,200).path("restrictions").get(0).path("notice").asText()).isEqualTo("临时公告测试");
        get("/admin/closures/"+id+"/orders",tourist,403);
        closures.scanOnce();closures.scanOnce();messages.scanOnce();messages.scanOnce();
        assertThat(messageCount(first,"CLOSURE")).isEqualTo(1);assertThat(messageCount(second,"CLOSURE")).isEqualTo(1);
        var row=follow(id,first);assertThat(row.path("state").asText()).isEqualTo("PENDING");
        assertThat(row.path("action").asText()).isEqualTo("REFUND_AVAILABLE");
        var page=get("/admin/closures/"+id+"/orders?limit=1",admin,200);
        String cursor=page.path("nextCursor").asText();
        assertThat(get("/admin/closures/"+id+"/orders?limit=1&cursor="+cursor,admin,200).path("items").get(0).path("id").asText())
                .isNotEqualTo(page.path("items").get(0).path("id").asText());
        get("/admin/closures/"+id+"/orders?state=DONE&cursor="+cursor,admin,400);
        Map<String,Object> handling=Map.of("version",row.path("version").asLong(),"assignee","演示负责人","opinion","说明原规则","state","DONE","requestId",rid("handle"));
        String path="/admin/closures/"+id+"/orders/"+first+"/handling";
        send("PUT",path,tourist,handling,403);
        JsonNode saved=send("PUT",path,admin,handling,200);assertThat(saved.path("state").asText()).isEqualTo("DONE");
        assertThat(send("PUT",path,admin,handling,200)).isEqualTo(saved);
        assertThat(fingerprint(session)).isEqualTo(ledger);
        assertThat(get("/orders/"+first,tourist,200).path("status").asText()).isEqualTo("PAID");
        post("/orders/"+second+"/cancel",other,Map.of("requestId",rid("cancel")),200);
        assertThat(follow(id,second).path("state").asText()).isEqualTo("NO_ACTION");
        String afterCancel=fingerprint(session);
        var release=Map.of("version",list(site).get(0).path("controlVersion").asLong(),"reason","提前解除","requestId",rid("release"));
        var reopened=post("/admin/closures/"+id+"/reopen",admin,release,200);
        assertThat(reopened.path("announcement").path("state").asText()).isEqualTo("REOPENED");
        assertThat(post("/admin/closures/"+id+"/reopen",admin,release,200).path("replayed").asBoolean()).isTrue();
        messages.scanOnce();assertThat(messageCount(first,"RECOVERY")).isEqualTo(1);assertThat(messageCount(second,"RECOVERY")).isZero();
        assertThat(fingerprint(session)).isEqualTo(afterCancel);
        var cancelled=get("/orders/"+second,other,200);
        assertThat(cancelled.path("status").asText()).isEqualTo("CLOSED");
        assertThat(cancelled.path("closeReason").asText()).isEqualTo("CANCELLED_BY_TOURIST");
    }

    @Test void salesPausePreservesExistingPayAndRedemptionAndAdjacentBooking()throws Exception {
        Site site=site("SALES");String first=session(site,"S1",at(60),at(120),20,"FULL_REFUND_BEFORE_START");
        String adjacent=session(site,"S2",at(120),at(180),20,"FULL_REFUND_BEFORE_START");
        String pending=book(first,"held",2,tourist);String checker=checker(site);
        var announcement=publish(input(site,"SALES_PAUSE",at(60),at(120)),"pause");
        assertThat(get("/sessions/"+first,null,200).path("bookReason").asText()).isEqualTo("SALES_PAUSED");
        assertThat(post("/orders",tourist,bookBody(first,"denied",1),409).path("code").asText()).isEqualTo("SALES_PAUSED");
        book(adjacent,"adjacent",1,other);
        assertThat(get("/orders/"+pending,tourist,200).path("canPay").asBoolean()).isTrue();
        var issued=pay(pending,"held",2,tourist,200);assertThat(issued.path("tickets").get(0).path("canDisplayCode").asBoolean()).isTrue();
        String ticket=issued.path("tickets").get(0).path("ticketCode").asText();
        closures.scanOnce();messages.scanOnce();assertThat(follow(id(announcement),pending).path("action").asText()).isEqualTo("NO_ACTION");
        assertThat(messageCount(pending,"CLOSURE")).isZero();
        clock.move(at(60).toInstant());assertThat(check(checker,ticket,200).path("canConfirm").asBoolean()).isTrue();
        String ledger=fingerprint(first);redeem(checker,ticket,"redeem",201);assertThat(fingerprint(first)).isEqualTo(ledger);
        clock.move(at(120).toInstant());closures.scanOnce();closures.scanOnce();messages.scanOnce();
        assertThat(list(site).get(0).path("state").asText()).isEqualTo("ENDED");assertThat(messageCount(pending,"RECOVERY")).isZero();
    }

    @Test void overlappingEarlyReleaseResumesPendingPaymentAndFailedFollowupRetries()throws Exception {
        Site site=site("EARLY");String session=session(site,"S1",at(60),at(180),30,"FULL_REFUND_BEFORE_START");
        String pending=book(session,"pending",1,tourist), paid=book(session,"paid",2,other);pay(paid,"paid",2,other,200);
        var first=publish(input(site,"TEMPORARY_CLOSURE",at(60),at(120)),"one");
        var stale=preview(input(site,"TEMPORARY_CLOSURE",at(70),at(130)));
        clock.move(base.plusSeconds(1));
        var second=publish(input(site,"TEMPORARY_CLOSURE",at(70),at(120)),"two");
        assertThat(post("/admin/closures",admin,command(stale,"stale-version"),409).path("code").asText()).isEqualTo("CLOSURE_PREVIEW_CHANGED");
        long firstId=Long.parseLong(id(first));
        String trigger="m58_handling_"+suffix;
        db.sql("CREATE TRIGGER "+trigger+" BEFORE UPDATE ON closure_impacted_orders FOR EACH ROW BEGIN IF NEW.closure_id="+firstId+" AND NEW.state='PENDING' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='M58 injected'; END IF; END").update();
        try { closures.scanOnce();assertThat(follow(id(first),pending).path("attempts").asInt()).isEqualTo(1); }
        finally {db.sql("DROP TRIGGER "+trigger).update();}
        clock.move(base.plusSeconds(12));closures.scanOnce();messages.scanOnce();
        var row=follow(id(first),pending);assertThat(row.path("state").asText()).isEqualTo("PENDING");
        String path="/admin/closures/"+id(first)+"/orders/"+pending+"/handling";
        var retry=Map.of("requestId",rid("retry"),"version",row.path("version").asLong(),"state","RETRY","assignee","负责人","opinion","继续核对");
        send("PUT",path,admin,retry,200);closures.scanOnce();assertThat(follow(id(first),pending).path("state").asText()).isEqualTo("PENDING");
        var staleEdit=new LinkedHashMap<>(retry);staleEdit.put("requestId",rid("stale-handling"));
        assertThat(send("PUT",path,admin,staleEdit,409).path("code").asText()).isEqualTo("HANDLING_VERSION_CHANGED");
        clock.move(base.plusSeconds(13));
        post("/admin/closures/"+id(first)+"/reopen",admin,Map.of("version",list(site).get(0).path("controlVersion").asLong(),"reason","发布后解除一项","requestId",rid("release1")),200);
        messages.scanOnce();assertThat(messageCount(pending,"RECOVERY")).isZero();assertThat(messageCount(paid,"RECOVERY")).isZero();
        assertThat(get("/orders/"+pending,tourist,200).path("canPay").asBoolean()).isFalse();
        clock.move(base.plusSeconds(14));
        post("/admin/closures/"+id(second)+"/reopen",admin,Map.of("version",list(site).get(0).path("controlVersion").asLong(),"reason","全部解除","requestId",rid("release2")),200);
        messages.scanOnce();messages.scanOnce();
        assertThat(messageCount(pending,"RECOVERY")).isEqualTo(1);assertThat(messageCount(paid,"RECOVERY")).isEqualTo(1);
        assertThat(get("/orders/"+pending,tourist,200).path("canPay").asBoolean()).isTrue();
        pay(pending,"resumed",1,tourist,200);
        assertThat(issuance(pending,tourist).path("tickets").size()).isEqualTo(1);
    }

    @Test void partialUseAndFrozenRefundRemainInOriginalWorkflow()throws Exception {
        Site site=site("REFUND");String session=session(site,"S1",at(60),at(180),30,"FULL_REFUND_BEFORE_START");
        String checker=checker(site), partial=book(session,"partial",2,tourist), frozen=book(session,"frozen",2,other);
        var paid=pay(partial,"partial",2,tourist,200);pay(frozen,"frozen",2,other,200);
        var refund=post("/orders/"+frozen+"/refund-applications",other,Map.of("requestId",rid("apply"),"reason","按原退票规则"),201);
        String refundNo=refund.path("refundNo").asText();
        clock.move(at(60).toInstant());redeem(checker,paid.path("tickets").get(0).path("ticketCode").asText(),"partial-use",201);
        var body=input(site,"TEMPORARY_CLOSURE",at(70),at(100));var impact=preview(body);
        assertThat(impact.path("counts").path("partiallyUsed").asInt()).isEqualTo(1);
        assertThat(impact.path("counts").path("refundProcessing").asInt()).isEqualTo(1);
        String ledger=fingerprint(session);
        String id=id(post("/admin/closures",admin,command(impact,"publish"),200).path("announcement"));
        closures.scanOnce();messages.scanOnce();
        assertThat(follow(id,partial).path("publishedUsed").asInt()).isEqualTo(1);
        assertThat(follow(id,partial).path("action").asText()).isEqualTo("ASSISTANCE");
        assertThat(follow(id,frozen).path("action").asText()).isEqualTo("REFUND_PROCESSING");
        assertThat(issuance(frozen,other).path("tickets").get(0).path("canDisplayCode").asBoolean()).isFalse();
        post("/admin/refund-applications/"+refundNo+"/rejection",admin,Map.of("requestId",rid("reject"),"reason","按原流程驳回"),200);
        assertThat(get("/orders/"+frozen,other,200).path("status").asText()).isEqualTo("PAID");
        assertThat(follow(id,frozen).path("currentStatus").asText()).isEqualTo("PAID");
        assertThat(follow(id,frozen).path("action").asText()).isEqualTo("ASSISTANCE");
        clock.move(at(70).toInstant());assertThat(issuance(frozen,other).path("tickets").get(0).path("canDisplayCode").asBoolean()).isFalse();
        assertThat(fingerprint(session)).isEqualTo(ledger);
        assertThat(db.sql("SELECT COUNT(*) FROM ticket_redemptions WHERE attraction_id=?").param(site.id()).query(Long.class).single()).isEqualTo(1);
    }

    @Test void halfOpenMicrosecondBoundariesAndOverlappingNaturalRecovery()throws Exception{
        Site site=site("OVERLAP");String session=session(site,"S1",at(60),at(300),30,"NO_REFUND");
        String checker=checker(site),order=book(session,"multi",6,tourist);
        var tickets=pay(order,"multi",6,tourist,200).path("tickets");
        List<String> codes=new ArrayList<>();tickets.forEach(t->codes.add(t.path("ticketCode").asText()));
        var first=publish(input(site,"TEMPORARY_CLOSURE",at(180),at(240)),"first-close");
        var second=publish(input(site,"TEMPORARY_CLOSURE",at(225),at(270)),"second-close");
        closures.scanOnce();messages.scanOnce();assertThat(messageCount(order,"CLOSURE")).isEqualTo(2);
        assertThat(follow(id(first),order).path("action").asText()).isEqualTo("ASSISTANCE");
        String ledger=fingerprint(session);
        for(long offset:new long[]{-1,0,1}){
            clock.move(at(60).toInstant().plus(offset,ChronoUnit.MICROS));
            assertThat(check(checker,codes.get(0),200).path("canConfirm").asBoolean()).isEqualTo(offset>=0);
        }
        clock.move(at(60).toInstant());redeem(checker,codes.get(0),"first-redeem",201);
        clock.move(at(180).toInstant().minus(1,ChronoUnit.MICROS));redeem(checker,codes.get(1),"before-close",201);
        for(long offset:new long[]{0,1}){
            clock.move(at(180).toInstant().plus(offset,ChronoUnit.MICROS));
            assertThat(check(checker,codes.get(2),200).path("code").asText()).isEqualTo("TEMPORARY_CLOSURE");
            assertThat(redeem(checker,codes.get(2),"blocked"+offset,409).path("code").asText()).isEqualTo("TEMPORARY_CLOSURE");
            assertThat(issuance(order,tourist).path("tickets").get(2).path("canDisplayCode").asBoolean()).isFalse();
        }
        for(long offset:new long[]{-1,0,1}){
            clock.move(at(240).toInstant().plus(offset,ChronoUnit.MICROS));closures.scanOnce();messages.scanOnce();
            assertThat(check(checker,codes.get(2),200).path("canConfirm").asBoolean()).isFalse();
            assertThat(messageCount(order,"RECOVERY")).isZero();
        }
        for(long offset:new long[]{-1,0,1}){
            clock.move(at(270).toInstant().plus(offset,ChronoUnit.MICROS));closures.scanOnce();messages.scanOnce();
            assertThat(check(checker,codes.get(2),200).path("canConfirm").asBoolean()).isEqualTo(offset>=0);
            assertThat(issuance(order,tourist).path("tickets").get(2).path("canDisplayCode").asBoolean()).isEqualTo(offset>=0);
        }
        assertThat(messageCount(order,"RECOVERY")).isEqualTo(1);
        redeem(checker,codes.get(2),"after-closure",201);
        for(long offset:new long[]{-1,0,1}){
            clock.move(at(300).toInstant().plus(offset,ChronoUnit.MICROS));
            assertThat(check(checker,codes.get(3),200).path("canConfirm").asBoolean()).isEqualTo(offset<0);
        }
        assertThat(fingerprint(session)).isEqualTo(ledger);
        assertThat(db.sql("SELECT COUNT(*) FROM closure_events WHERE closure_id IN (?,?) AND event_kind='ENDED'")
                .params(Long.parseLong(id(first)),Long.parseLong(id(second))).query(Long.class).single()).isEqualTo(2);
        assertThat(get("/orders/"+order,tourist,200).path("status").asText()).isEqualTo("PAID");
        assertThat(issuance(order,tourist).path("tickets").get(0).path("canDisplayCode").asBoolean()).isFalse();
    }

    @Test void realBatchPublishingSkipsTwoTargetsAndRecoversFailedWrite()throws Exception{
        Site site=site("BATCH");LocalDate day=at(1440).toLocalDate();
        OffsetDateTime start=day.atTime(9,0).atOffset(ZoneOffset.ofHours(8));
        String existing=session(site,"S1",start,start.plusHours(1),10,"NO_REFUND");
        String original=fingerprint(existing);
        publish(input(site,"TEMPORARY_CLOSURE",start.plusDays(1),start.plusDays(1).plusHours(5)),"two-slots");
        var ticket=Map.of("code","ADULT","name","普通票","unitPriceFen",1000,"refundPolicyCode","NO_REFUND");
        var am=Map.of("start","09:00","end","10:00","capacity",10,"cutoffMinutes",5,"tickets",List.of(ticket));
        var pm=Map.of("start","13:00","end","14:00","capacity",10,"cutoffMinutes",5,"tickets",List.of(ticket));
        // A direct session-create request uses the same published control fact.
        var direct=post("/admin/sessions",admin,Map.of("requestId",rid("blocked-direct"),"sessionCode",site.code()+"-BAD","attractionCode",site.code(),
                "startsAt",start.plusDays(1).toString(),"endsAt",start.plusDays(1).plusHours(1).toString(),
                "salesCutoffAt",start.plusDays(1).minusMinutes(5).toString(),"capacity",10,"reason","演示"),409);
        assertThat(direct.path("code").asText()).isEqualTo("TEMPORARY_CLOSURE");
        var raw=Map.of("attractionCode",site.code(),"from",day.toString(),"to",day.plusDays(6).toString(),
                "weekdays",List.of(1,2,3,4,5,6,7),"excludedDates",List.of(),"slots",List.of(am,pm));
        var preview=post("/admin/session-batches/preview",admin,raw,200);
        assertThat(preview.path("total").asInt()).isEqualTo(14);assertThat(preview.path("skipped").asInt()).isEqualTo(3);
        var command=Map.of("input",preview.path("input"),"digest",preview.path("digest").asText(),"selected",preview.path("selected"),"requestId",rid("batch"));
        String trigger="m58_batch_"+suffix;
        db.sql("CREATE TRIGGER "+trigger+" BEFORE INSERT ON session_quota_events FOR EACH ROW BEGIN IF NEW.event_kind='CREATED' AND EXISTS (SELECT 1 FROM visit_sessions s WHERE s.id=NEW.session_id AND s.attraction_id="+site.id()+" AND s.starts_at='"+day.plusDays(2)+" 09:00:00') THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='M58 injected'; END IF; END").update();
        JsonNode failed;
        try {failed=post("/admin/session-batches",admin,command,200);assertThat(failed.path("failed").asInt()).isEqualTo(1);}
        finally{db.sql("DROP TRIGGER "+trigger).update();}
        var complete=post("/admin/session-batches",admin,command,200);
        assertThat(complete.path("batchId")).isEqualTo(failed.path("batchId"));assertThat(complete.path("created").asInt()).isEqualTo(11);
        assertThat(complete.path("skipped").asInt()).isEqualTo(3);
        assertThat(post("/admin/session-batches",admin,command,200).path("created").asInt()).isEqualTo(11);
        assertThat(db.sql("SELECT COUNT(*) FROM session_quota_events e JOIN visit_sessions s ON s.id=e.session_id WHERE s.attraction_id=? AND e.event_kind='CREATED'").param(site.id()).query(Long.class).single()).isEqualTo(12);
        assertThat(fingerprint(existing)).isEqualTo(original);
    }

    @Test void publicationAndBookingSerializeInBothCommitOrders()throws Exception {
        Site site=site("RACE");String session=session(site,"S1",at(60),at(180),20,"NO_REFUND");
        var body=input(site,"TEMPORARY_CLOSURE",at(60),at(100));
        var cmd=command(preview(body),"publish-race");
        var tx=new TransactionTemplate(manager);tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var executor=Executors.newFixedThreadPool(2);
        var committed=new CountDownLatch(1);var release=new CountDownLatch(1);
        Future<?> trade=executor.submit(()->tx.executeWithoutResult(status->{
            try {book(session,"race-first",1,tourist);committed.countDown();if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("trade timeout");}
            catch(Exception e){throw new IllegalStateException(e);}
        }));
        try {
            assertThat(committed.await(10,TimeUnit.SECONDS)).isTrue();
            Future<JsonNode> publication=executor.submit(()->post("/admin/closures",admin,cmd,409));
            Thread.sleep(200);assertThat(publication.isDone()).isFalse();release.countDown();trade.get(10,TimeUnit.SECONDS);
            assertThat(publication.get(10,TimeUnit.SECONDS).path("code").asText()).isEqualTo("CLOSURE_PREVIEW_CHANGED");
            assertThat(list(site).size()).isZero();
            var accepted=command(preview(body),"publish-second");var eventReady=new CountDownLatch(1);var eventRelease=new CountDownLatch(1);
            Future<?> publisher=executor.submit(()->tx.executeWithoutResult(status->{
                try {post("/admin/closures",admin,accepted,200);eventReady.countDown();if(!eventRelease.await(10,TimeUnit.SECONDS))throw new AssertionError("publication timeout");}
                catch(Exception e){throw new IllegalStateException(e);}
            }));
            try {
                assertThat(eventReady.await(10,TimeUnit.SECONDS)).isTrue();
                Future<JsonNode> booking=executor.submit(()->post("/orders",other,bookBody(session,"race-late",1),409));
                Thread.sleep(200);assertThat(booking.isDone()).isFalse();eventRelease.countDown();publisher.get(10,TimeUnit.SECONDS);
                assertThat(booking.get(10,TimeUnit.SECONDS).path("code").asText()).isEqualTo("TEMPORARY_CLOSURE");
            } finally{eventRelease.countDown();}
            assertThat(list(site).get(0).path("orderCount").asInt()).isEqualTo(1);
            assertThat(db.sql("SELECT COUNT(*) FROM ticket_orders WHERE session_code=?").param(session).query(Long.class).single()).isEqualTo(1);
        } finally{release.countDown();executor.shutdownNow();}
    }
}
