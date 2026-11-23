package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_therapist_delete;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-therapist-delete","app.jwt-secret=therapist-delete-isolated-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-app-id=","app.wechat.service-secret=",
    "app.wechat.customer-template=","app.wechat.service-template=","app.sms.secret-id=","app.sms.secret-key="
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TherapistDeletionIntegrationTest {
    @Autowired MockMvc mvc;@Autowired Data d;@Autowired AuthService auth;@Autowired CatalogService catalog;
    @Autowired AdminService admin;@Autowired BookingService bookings;@Autowired FilesApi files;
    @Autowired PlatformTransactionManager transactions;@Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    @BeforeAll void noOutbound(){scheduler.destroy();}
    String token(String uid){return auth.token(uid,"ADMIN",integer(d.one("SELECT token_version FROM app_user WHERE id=?",uid),"tokenVersion",0));}
    Map<String,Object> call(MockHttpServletRequestBuilder request,String uid,Object input,int status)throws Exception{
        if(uid!=null)request.header("Authorization","Bearer "+token(uid));
        if(input!=null)request.contentType("application/json").content(d.stringify(input));
        var response=mvc.perform(request).andReturn().getResponse();String body=response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status,response.getStatus(),body);return d.object(body);
    }
    String teacher(String store){
        String tid="delete-"+id();
        var profile=Map.of("grade","调理师","specialty","养护测试","serviceIds",List.of("moxa"),"image","/media/ritual.webp","showOnClient",true,"resting",false);
        d.update("INSERT INTO therapist VALUES(?,?,?,?,?)",tid,store,"删除测试老师",d.stringify(profile),true);return tid;
    }
    String appointment(String tid,String status,boolean intended,boolean assigned){
        String bid="YHT-"+id();String date=LocalDate.now(ZONE).plusDays(1).toString();
        d.update("INSERT INTO appointment(id,store_id,service_id,service_name,customer_name,phone,booking_date,start_time,headcount,therapist_intent_id,therapist_intent_name,assigned_therapist_id,member_claim,visited_claim,remark,sensitive_consent,status,source,version,created_at,updated_at,idempotency_owner,idempotency_key,request_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            bid,"yuyao","moxa","扶阳悬灸","历史预约客户","13900007711",date,"10:00",1,intended?tid:"",intended?"删除测试老师":"门店安排",assigned?tid:null,"UNKNOWN","NO","历史备注",false,status,"PHONE",1,now(),now(),"test",id(),"hash");
        d.update("INSERT INTO appointment_history VALUES(?,?,?,?,?,?)",id(),bid,status,"保留处理记录","测试店长",now());return bid;
    }
    List<Map<String,Object>> list(String path,String uid)throws Exception{
        var req=get(path);if(uid!=null)req.header("Authorization","Bearer "+token(uid));
        var response=mvc.perform(req).andReturn().getResponse();assertEquals(200,response.getStatus());
        return d.json.readValue(response.getContentAsString(StandardCharsets.UTF_8),new com.fasterxml.jackson.core.type.TypeReference<>(){});
    }
    boolean listed(String path,String uid,String tid)throws Exception{return list(path,uid).stream().anyMatch(t->tid.equals(str(t,"id")));}
    Map<String,Object> profile(String tid){return d.object(d.one("SELECT profile_json FROM therapist WHERE id=?",tid).get("profileJson"));}

    @Test void deletionHidesBothListsPreservesOthersAndAuditsOnlyOnce()throws Exception{
        String tid=teacher("yuyao"),other=teacher("shanghai");var unchanged=d.one("SELECT * FROM therapist WHERE id=?",other);
        assertTrue(listed("/api/admin/therapists","hq",tid));assertTrue(listed("/api/stores/yuyao/therapists",null,tid));
        assertEquals(true,call(delete("/api/admin/therapists/"+tid),"hq",null,200).get("deleted"));
        assertFalse(listed("/api/admin/therapists","hq",tid));assertFalse(listed("/api/admin/therapists?storeId=yuyao","yuyao-manager",tid));
        assertFalse(listed("/api/stores/yuyao/therapists",null,tid));
        assertEquals(unchanged,d.one("SELECT * FROM therapist WHERE id=?",other));
        assertFalse(bool(d.one("SELECT enabled FROM therapist WHERE id=?",tid),"enabled"));
        assertEquals("hq",profile(tid).get("deletedBy"));assertFalse(str(profile(tid),"deletedAt").isBlank());
        call(delete("/api/admin/therapists/"+tid),"hq",null,200);
        assertEquals(1,d.count("SELECT COUNT(*) FROM audit_log WHERE action='therapist.delete' AND target_id=?",tid));
    }
    @Test void deletionRequiresWritePermissionAndOwnStore()throws Exception{
        String tid=teacher("yuyao"),other=teacher("shanghai");
        call(delete("/api/admin/therapists/"+tid),null,null,401);
        call(delete("/api/admin/therapists/"+tid),"yuyao-frontdesk",null,403);
        call(delete("/api/admin/therapists/"+tid),"bai-manager",null,404);
        call(delete("/api/admin/therapists/"+other),"yuyao-manager",null,404);
        assertFalse(bool(profile(tid),"deleted"));assertFalse(bool(profile(other),"deleted"));
        call(delete("/api/admin/therapists/"+tid),"yuyao-manager",null,200);
        assertEquals("yuyao-manager",profile(tid).get("deletedBy"));
        call(delete("/api/admin/therapists/unknown-teacher"),"hq",null,404);
    }
    @ParameterizedTest @ValueSource(strings={"PENDING","CONFIRMED","ARRIVED"})
    void activeIntentAndAssignmentEachPreventDeletion(String status)throws Exception{
        for(boolean intent:List.of(true,false)){
            String tid=teacher("yuyao");appointment(tid,status,intent,!intent);var original=d.one("SELECT * FROM therapist WHERE id=?",tid);
            var failure=call(delete("/api/admin/therapists/"+tid),"hq",null,409);
            assertTrue(str(failure,"message").contains("1笔未结束预约"));assertEquals(original,d.one("SELECT * FROM therapist WHERE id=?",tid));
            assertEquals(0,d.count("SELECT COUNT(*) FROM audit_log WHERE action='therapist.delete' AND target_id=?",tid));
        }
    }
    @ParameterizedTest @ValueSource(strings={"COMPLETED","CANCELLED","NO_SHOW"})
    void historicalAppointmentsAndTeacherNamesSurviveDeletion(String status)throws Exception{
        String tid=teacher("yuyao"),bid=appointment(tid,status,true,true);var original=bookings.get(bid);var before=bookings.view(original,true);
        call(delete("/api/admin/therapists/"+tid),"hq",null,200);
        assertEquals(original,bookings.get(bid));var after=bookings.view(bookings.get(bid),true);
        assertEquals(before.get("history"),after.get("history"));assertEquals("删除测试老师",after.get("assignedTherapistName"));
        assertEquals("删除测试老师",after.get("therapistIntentName"));assertEquals(1,d.count("SELECT COUNT(*) FROM appointment_history WHERE appointment_id=?",bid));
    }
    byte[] workbook(String... ids)throws Exception{
        List<List<Object>> rows=new ArrayList<>();for(String tid:ids)rows.add(List.of(tid,"重新导入老师","yuyao","调理师","养护","moxa","true","true","false"));
        return files.workbook("therapists.xlsx",files.headers("therapists"),rows).getBody();
    }
    Map<String,Object> importFile(byte[] data,boolean commit,int status)throws Exception{
        return call(multipart("/api/admin/imports/therapists").file(new MockMultipartFile("file","therapists.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",data)).param("commit",Boolean.toString(commit)),"hq",null,status);
    }
    @Test void staleEditsAndOldWorkbookCannotReviveDeletedTeachersOrPartiallyImport()throws Exception{
        String tid=teacher("yuyao"),fresh="fresh-"+id();var edit=new LinkedHashMap<>(catalog.therapists("yuyao",false).stream().filter(t->tid.equals(t.get("id"))).findFirst().orElseThrow());
        byte[] file=workbook(fresh,tid);assertEquals(true,importFile(file,false,200).get("valid"));
        call(delete("/api/admin/therapists/"+tid),"hq",null,200);
        edit.put("deleted",false);call(put("/api/admin/therapists"),"hq",edit,409);
        var plan=importFile(file,false,200);assertEquals(false,plan.get("valid"));assertTrue(d.stringify(plan).contains("资料编号已删除"));
        importFile(file,true,400);assertEquals(0,d.count("SELECT COUNT(*) FROM therapist WHERE id=?",fresh));assertTrue(bool(profile(tid),"deleted"));
    }
    @Test void deletionMetadataCannotBeInjectedThroughOrdinarySave()throws Exception{
        String tid=teacher("yuyao");var edit=new LinkedHashMap<>(catalog.therapists("yuyao",false).stream().filter(t->tid.equals(t.get("id"))).findFirst().orElseThrow());
        edit.put("deleted",true);edit.put("deletedBy","forged");edit.put("deletedAt","forged");
        call(put("/api/admin/therapists"),"hq",edit,200);
        for(String key:List.of("deleted","deletedBy","deletedAt"))assertFalse(profile(tid).containsKey(key));
        assertTrue(listed("/api/stores/yuyao/therapists",null,tid));
    }
    @Test void deletedTeacherCannotBeRequestedOrAssignedEvenIfEnabledFlagIsStale()throws Exception{
        String tid=teacher("yuyao");call(delete("/api/admin/therapists/"+tid),"hq",null,200);
        d.update("UPDATE therapist SET enabled=TRUE WHERE id=?",tid);
        var input=new LinkedHashMap<String,Object>(Map.of("storeId","yuyao","serviceId","moxa","date",LocalDate.now(ZONE).plusDays(1).toString(),"startTime","11:00","name","测试客户","phone","13900007712","therapistIntentId",tid,"memberClaim","UNKNOWN","visitedClaim","NO","source","PHONE"));
        call(post("/api/admin/appointments").header("Idempotency-Key",id()),"hq",input,400);
        String bid=appointment("", "PENDING",false,false);
        call(patch("/api/admin/appointments/"+bid),"hq",Map.of("action","assign","version",1,"assignedTherapistId",tid),400);
        assertFalse(listed("/api/stores/yuyao/therapists",null,tid));assertFalse(listed("/api/admin/therapists","hq",tid));
    }
    @Test void deletionWaitsForStoreBookingLockAndRechecksJustCommittedAppointment()throws Exception{
        String tid=teacher("yuyao");var executor=Executors.newSingleThreadExecutor();
        try{
            final Future<?>[] pending=new Future<?>[1];
            new TransactionTemplate(transactions).executeWithoutResult(tx->{
                catalog.guard("store:yuyao");var entered=new CountDownLatch(1);
                pending[0]=executor.submit(()->{entered.countDown();return call(delete("/api/admin/therapists/"+tid),"hq",null,409);});
                try{assertTrue(entered.await(2,TimeUnit.SECONDS));assertThrows(TimeoutException.class,()->pending[0].get(200,TimeUnit.MILLISECONDS));}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
                appointment(tid,"PENDING",true,false);
            });
            pending[0].get(5,TimeUnit.SECONDS);assertFalse(bool(profile(tid),"deleted"));
        }finally{executor.shutdownNow();}
    }
}
