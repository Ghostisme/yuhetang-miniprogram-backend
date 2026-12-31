package com.yuwatang.reservation;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_store_schedule_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-store-schedule-test-data","app.jwt-secret=store-schedule-test-only-secret-at-least-32-chars",
    "app.admin-password=schedule-tests-only-password","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.customer-template=","app.wechat.service-template="
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StoreScheduleIntegrationTest {
    @Autowired Data d; @Autowired AuthService auth; @Autowired CatalogService catalog;
    @Autowired BookingService bookings; @Autowired MockMvc mvc;
    @Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    final String store="yuyao",path="/api/admin/stores/yuyao/slots";
    final String day=LocalDate.now(ZONE).plusDays(1).toString();
    final Admin hq=new Admin("hq","Schedule tests","",Set.of("hq"),Set.of("rules:write"),true);
    String manager,frontdesk,other,customer;

    @BeforeAll void isolate()throws Exception{
        try(var c=d.jdbc.getDataSource().getConnection()){
            if(!c.getMetaData().getURL().startsWith("jdbc:h2:mem:yht_store_schedule_test"))throw new IllegalStateException("Only the isolated schedule fixture may be used.");
        }
        scheduler.destroy();
    }
    @BeforeEach void reset(){
        for(String table:List.of("notification_outbox","pms_outbox","appointment_history","appointment","slot_override","store_customer","customer_profile","audit_log"))d.update("DELETE FROM "+table);
        d.update("UPDATE store SET rules_json=?",d.stringify(Bootstrap.defaultRules()));
        manager=token("yuyao-manager");frontdesk=token("yuyao-frontdesk");other=token("bai-manager");
        String openid="schedule-"+id();auth.customerSession(openid,true);customer=str(d.one("SELECT id FROM customer_identity WHERE openid=?",openid),"id");
    }
    String token(String id){return auth.token(id,"ADMIN",integer(d.one("SELECT token_version FROM app_user WHERE id=?",id),"tokenVersion",0));}
    Map<String,Object> request(MockHttpServletRequestBuilder req,String token,Object body,int status)throws Exception{
        if(token!=null)req.header("Authorization","Bearer "+token);
        if(body!=null)req.contentType("application/json").content(d.stringify(body));
        var result=mvc.perform(req).andReturn().getResponse();
        String text=result.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);assertEquals(status,result.getStatus(),text);
        return d.object(text);
    }
    Map<String,Object> input(String date,String time,int cap,boolean closed){return new LinkedHashMap<>(Map.of("date",date,"time",time,"capacity",cap,"closed",closed,"createOnly",true));}
    Map<String,Object> deletion(String date,String time,int cap,boolean closed){return new LinkedHashMap<>(Map.of("date",date,"time",time,"expectedCapacity",cap,"expectedClosed",closed));}
    Map<String,Object> moving(String oldDate,String oldTime,int oldCap,boolean oldClosed,String date,String time,int cap,boolean closed){
        var body=input(date,time,cap,closed);body.putAll(Map.of("originalDate",oldDate,"originalTime",oldTime,"expectedCapacity",oldCap,"expectedClosed",oldClosed));return body;
    }
    int capacity(String date,String time){return catalog.capacity(store,date,time,catalog.rules(store));}
    Map<String,Object> publicSlot(String date,String time){return ((List<Map<String,Object>>)catalog.slots(store,date).get("slots")).stream().filter(s->time.equals(s.get("time"))).findFirst().orElseThrow();}
    void create(String time,int headcount){
        bookings.create(new LinkedHashMap<>(Map.ofEntries(Map.entry("storeId",store),Map.entry("serviceId","moxa"),Map.entry("date",day),Map.entry("startTime",time),Map.entry("headcount",headcount),Map.entry("name","排班回归测试"),Map.entry("phone","13988000001"),Map.entry("privacyConsent",true),Map.entry("memberClaim","UNKNOWN"),Map.entry("visitedClaim","UNKNOWN"))),customer,null,id());
    }

    @Test void deleteRequiresPermissionAndStoreScope()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:00",4,true));var body=deletion(day,"10:00",4,true);
        request(delete(path),null,body,401);request(delete(path),frontdesk,body,403);request(delete(path),other,body,404);
        assertEquals(1,catalog.slotOverrides(store).size());
        request(delete(path),manager,body,200);assertTrue(catalog.slotOverrides(store).isEmpty());
        assertEquals(1,d.count("SELECT COUNT(*) FROM audit_log WHERE action='slots.delete'"));
    }
    @Test void deletingOneClosedSlotRestoresItAndPreservesOtherStoreAndSlot()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:00",4,true));catalog.slotOverride(hq,store,input(day,"10:15",4,true));
        catalog.slotOverride(hq,"bai-le-men",input(day,"10:00",4,true));
        assertFalse(bool(publicSlot(day,"10:00"),"available"));request(delete(path),manager,deletion(day,"10:00",4,true),200);
        assertEquals(4,integer(publicSlot(day,"10:00"),"capacity",-1));assertTrue(bool(publicSlot(day,"10:00"),"available"));
        assertEquals(0,capacity(day,"10:15"));assertEquals(1,catalog.slotOverrides("bai-le-men").size());
    }
    @Test void deletingWholeDayClosureRestoresDailyCapacities()throws Exception{
        catalog.slotOverride(hq,store,input(day,"*",4,true));
        for(String time:List.of("10:00","13:00","21:45"))assertEquals(0,capacity(day,time));
        request(delete(path),manager,deletion(day,"*",4,true),200);
        for(String time:List.of("10:00","13:00","21:45"))assertEquals(4,capacity(day,time));
    }
    @Test void dayAndSpecificSlotCannotBeAddedTogetherInEitherOrder()throws Exception{
        request(put(path),manager,input(day,"*",4,false),200);
        request(put(path),manager,input(day,"13:00",4,true),409);
        request(delete(path),manager,deletion(day,"*",4,false),200);
        request(put(path),manager,input(day,"13:00",4,true),200);
        request(put(path),manager,input(day,"*",4,true),409);assertEquals(1,catalog.slotOverrides(store).size());
    }
    @Test void temporaryScheduleCannotOverrideAnExplicitRestDay()throws Exception{
        var rules=Bootstrap.defaultRules();rules.put("closedDates",List.of(day));catalog.saveRules(hq,store,rules);
        var result=request(put(path),manager,input(day,"10:00",6,false),409);assertTrue(str(result,"message").contains("整日休店"));
        assertEquals(0,capacity(day,"10:00"));assertTrue(catalog.slotOverrides(store).isEmpty());
    }
    @Test void restDayCannotSilentlyShadowAnExistingTemporarySchedule()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:00",6,false));var rules=Bootstrap.defaultRules();rules.put("closedDates",List.of(day));
        request(put("/api/admin/stores/yuyao/rules"),manager,rules,409);assertTrue(d.strings(catalog.rules(store).get("closedDates")).isEmpty());
        request(delete(path),manager,deletion(day,"10:00",6,false),200);
        request(put("/api/admin/stores/yuyao/rules"),manager,rules,200);assertEquals(0,capacity(day,"10:00"));
    }
    @Test void editingCanChangeDateAndTimeAtomically()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:00",4,true));String later=LocalDate.parse(day).plusDays(1).toString();
        request(put(path),manager,moving(day,"10:00",4,true,later,"13:00",6,false),200);
        assertEquals(1,catalog.slotOverrides(store).size());assertEquals(later,catalog.slotOverrides(store).get(0).get("bookingDate"));
        assertEquals(4,capacity(day,"10:00"));assertEquals(6,capacity(later,"13:00"));
    }
    @Test void editingCanSwitchBetweenWholeDayAndOneSlotWithoutLeavingOldRecord()throws Exception{
        catalog.slotOverride(hq,store,input(day,"*",4,true));
        request(put(path),manager,moving(day,"*",4,true,day,"13:00",4,true),200);
        assertEquals(4,capacity(day,"10:00"));assertEquals(0,capacity(day,"13:00"));
        request(put(path),manager,moving(day,"13:00",4,true,day,"*",4,true),200);
        assertEquals(1,catalog.slotOverrides(store).size());assertEquals(0,capacity(day,"10:00"));
    }
    @Test void duplicateCreateAndMoveOntoAnotherRecordAreRejected()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:00",5,false));catalog.slotOverride(hq,store,input(day,"13:00",6,false));
        request(put(path),manager,input(day,"10:00",2,false),409);
        request(put(path),manager,moving(day,"10:00",5,false,day,"13:00",2,false),409);
        assertEquals(5,capacity(day,"10:00"));assertEquals(6,capacity(day,"13:00"));
    }
    @Test void staleEditAndDeleteCannotOverwriteConcurrentWork()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:00",5,false));
        request(put(path),manager,moving(day,"10:00",5,false,day,"10:00",6,false),200);
        request(delete(path),manager,deletion(day,"10:00",5,false),409);
        request(put(path),manager,moving(day,"10:00",5,false,day,"13:00",2,false),409);
        request(delete(path),manager,Map.of("date",day,"time","10:00"),409);assertEquals(6,capacity(day,"10:00"));
    }
    @Test void deletingMissingRecordIsExplicitConflictRatherThanSilentSuccess()throws Exception{
        request(delete(path),manager,deletion(day,"13:00",4,false),409);
    }
    @Test void removingCapacityExpansionCannotInvalidateAcceptedReservations()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:00",8,false));create("10:00",4);create("10:00",2);
        request(delete(path),manager,deletion(day,"10:00",8,false),409);
        request(put(path),manager,moving(day,"10:00",8,false,day,"13:00",8,false),409);
        assertEquals(8,capacity(day,"10:00"));assertEquals(6,catalog.used(store,day,"10:00",null));
        assertEquals(2,d.count("SELECT COUNT(*) FROM appointment"));assertEquals(1,catalog.slotOverrides(store).size());
    }
    @Test void removingUnusedExpansionPreservesAppointmentsAndUsesDailyRule()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:00",8,false));create("10:00",2);
        request(delete(path),manager,deletion(day,"10:00",8,false),200);
        assertEquals(4,capacity(day,"10:00"));assertEquals(2,catalog.used(store,day,"10:00",null));
    }
    @Test void closingOrReducingOccupiedSlotIsRejectedAndOtherSlotsRemainEditable()throws Exception{
        create("10:00",3);
        request(put(path),manager,input(day,"*",4,true),409);request(put(path),manager,input(day,"10:00",2,false),409);
        request(put(path),manager,input(day,"10:15",4,true),200);
        assertEquals(4,capacity(day,"10:00"));assertEquals(0,capacity(day,"10:15"));
    }
    @Test void invalidTimesDatesAndCapacitiesNeverCreateRecords()throws Exception{
        for(String time:List.of("oops","09:00","10:07","22:00","10:00:00"))request(put(path),manager,input(day,time,4,false),400);
        for(String date:List.of("2026-02-30","2026-99-99",LocalDate.now(ZONE).minusDays(1).toString(),LocalDate.now(ZONE).plusDays(367).toString()))request(put(path),manager,input(date,"10:00",4,false),400);
        for(int cap:List.of(-1,101))request(put(path),manager,input(day,"10:00",cap,false),400);
        assertTrue(catalog.slotOverrides(store).isEmpty());
    }
    @Test void schedulingAheadIsIndependentOfCustomerBookingWindow()throws Exception{
        String future=LocalDate.now(ZONE).plusDays(30).toString();
        request(put(path),manager,input(future,"*",4,true),200);assertEquals(0,capacity(future,"10:00"));
        var error=assertThrows(ResponseStatusException.class,()->catalog.slots(store,future));assertEquals(400,error.getStatusCode().value());
    }
    @Test void legacyOverlapCanBeCleanedUpWithoutReopeningExplicitRestDays()throws Exception{
        d.update("INSERT INTO slot_override(store_id,booking_date,start_time,capacity,closed) VALUES(?,?,?,?,?)",store,day,"*",6,false);
        d.update("INSERT INTO slot_override(store_id,booking_date,start_time,capacity,closed) VALUES(?,?,?,?,?)",store,day,"13:00",4,true);
        assertEquals(0,capacity(day,"13:00"));assertEquals(0,integer(publicSlot(day,"13:00"),"capacity",-1));assertEquals(6,capacity(day,"10:00"));
        var rules=Bootstrap.defaultRules();rules.put("closedDates",List.of(day));d.update("UPDATE store SET rules_json=? WHERE id=?",d.stringify(rules),store);
        request(delete(path),manager,deletion(day,"*",6,false),200);request(delete(path),manager,deletion(day,"13:00",4,true),200);
        assertEquals(0,capacity(day,"13:00"));assertEquals(List.of(day),d.strings(catalog.rules(store).get("closedDates")));
    }
    @Test void changingRulesCannotOrphanTemporaryStartTimes()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:15",4,true));var rules=Bootstrap.defaultRules();rules.put("interval",30);
        request(put("/api/admin/stores/yuyao/rules"),manager,rules,200);assertEquals(30,integer(catalog.rules(store),"interval",0));
        assertEquals(4,capacity(day,"10:00"));assertEquals(0,capacity(day,"10:15"));
        request(delete(path),manager,deletion(day,"10:15",4,true),200);assertEquals(4,capacity(day,"10:15"));
    }
    @Test void legacySameKeyUpsertRemainsCompatibleButStillChecksSafety()throws Exception{
        var body=input(day,"10:00",5,false);body.remove("createOnly");request(put(path),manager,body,200);
        body.put("capacity",6);request(put(path),manager,body,200);assertEquals(1,catalog.slotOverrides(store).size());assertEquals(6,capacity(day,"10:00"));
    }
    @Test void twoSimultaneousEditorsCannotBothMoveTheSameOriginalRecord()throws Exception{
        catalog.slotOverride(hq,store,input(day,"10:00",5,false));var executor=Executors.newFixedThreadPool(2);var latch=new CountDownLatch(1);
        try{
            List<Future<Boolean>> results=new ArrayList<>();
            for(String time:List.of("13:00","14:00"))results.add(executor.submit(()->{latch.await();try{catalog.slotOverride(hq,store,moving(day,"10:00",5,false,day,time,6,false));return true;}catch(ResponseStatusException e){assertEquals(409,e.getStatusCode().value());return false;}}));
            latch.countDown();int successes=0;for(var result:results)if(result.get(15,TimeUnit.SECONDS))successes++;
            assertEquals(1,successes);assertEquals(1,catalog.slotOverrides(store).size());assertNotEquals("10:00",catalog.slotOverrides(store).get(0).get("startTime"));
        }finally{executor.shutdownNow();}
    }
    @Test void expiredLegacyRecordCanStillBeDeleted()throws Exception{
        String yesterday=LocalDate.now(ZONE).minusDays(1).toString();d.update("INSERT INTO slot_override(store_id,booking_date,start_time,capacity,closed) VALUES(?,?,?,?,?)",store,yesterday,"*",4,true);
        request(delete(path),manager,deletion(yesterday,"*",4,true),200);assertEquals(0,d.count("SELECT COUNT(*) FROM slot_override"));
    }
}
