package com.yuwatang.reservation;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={
 "spring.datasource.url=jdbc:h2:mem:yht_discovery;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
 "spring.datasource.username=sa","spring.datasource.password=","app.mode=local","app.member-data.source=KU52",
 "app.data-dir=target-member-discovery/isolated","app.jwt-secret=discovery-test-only-more-than-32-characters",
 "app.admin-password=Yht@9800dev","app.pms.enabled=false","app.wechat.app-id=","app.wechat.secret=",
 "app.ku52.sync-token=discovery-fixture-key-more-than-thirty-two-characters","app.ku52.scan-initial-delay-ms=3600000"
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Ku52DiscoveryIntegrationTest {
 @Autowired Data d;@Autowired Ku52MemberDiscovery discovery;@Autowired MockMvc mvc;@Autowired ScheduledAnnotationBeanPostProcessor scheduler;
 @BeforeAll void stop(){scheduler.destroy();}
 @BeforeEach void clean(){d.update("DELETE FROM ku52_member_discovery");d.update("DELETE FROM store_customer");d.update("DELETE FROM customer_profile");}
 Map<String,Object> row(){
  var row=new LinkedHashMap<String,Object>();row.putAll(Map.of("sourceShop","1030","sourceMember","98760001","storeId","yuyao","name","增量测试甲","phone","13900008601","haveCardCode","20","sourceCreatedAt","2026-12-01T09:00:00+08:00","firstCardAt","2026-12-01T09:10:00+08:00"));
  row.put("source",Map.of("birthday","1990-01-01","sex",1));return row;
 }
 Map<String,Object> body(Map<String,Object> row){return Map.of("from","2026-11-10T00:00:00+08:00","until","2026-12-11T00:00:00+08:00","members",List.of(row));}
 String profile(String phone,String external,boolean member,String name){String pid=id();d.update("INSERT INTO customer_profile VALUES(?,?,?,?,?,?,?,?,?)",pid,phone,name,member,"","yuyao","保留原备注",external,now());return pid;}
 String receipt(String key){return str(d.one("SELECT state FROM ku52_member_discovery WHERE source_key=?",key),"state");}
 @Test void newIdentityIsQueuedWithoutMoneyOrAssumedFirstChargeStore(){
  var result=discovery.accept(body(row()));assertEquals(1,result.get("processed"));assertEquals(false,result.get("financialWrites"));
  var p=d.one("SELECT * FROM customer_profile WHERE external_id='ku52:1030:98760001'");
  assertTrue(bool(p,"memberVerified"));assertNull(p.get("originalStoreId"));assertEquals("13900008601",p.get("phone"));
  assertEquals(1,d.count("SELECT COUNT(*) FROM store_customer WHERE customer_profile_id=? AND store_id='yuyao'",p.get("id")));
  assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_sync_job WHERE customer_profile_id=?",p.get("id")));
  assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_member_card"));assertEquals(0,d.count("SELECT COUNT(*) FROM member_wallet"));
  assertEquals("FIRST_RECHARGE_UNVERIFIED",d.one("SELECT review_reason FROM ku52_member_discovery").get("reviewReason"));
 }
 @Test void rerunsNeverDuplicateOrClearPendingOwnership(){
  discovery.accept(body(row()));discovery.accept(body(row()));
  assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));assertEquals(1,d.count("SELECT COUNT(*) FROM customer_import_key"));
  assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_member_discovery"));assertEquals(1,discovery.overview().get("needsReview"));
 }
 @Test void bothTimeBoundariesAreHalfOpen(){
  var first=row();first.put("sourceCreatedAt","2026-11-10T00:00:00+08:00");first.put("firstCardAt","");discovery.accept(body(first));
  assertEquals("CREATED",receipt("ku52:1030:98760001"));
  var last=row();last.put("sourceMember","98760002");last.put("phone","13900008602");last.put("sourceCreatedAt","2026-12-11T00:00:00+08:00");last.put("firstCardAt","");
  assertEquals(Map.of("OUT_OF_WINDOW",1),discovery.accept(body(last)).get("counts"));assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));
 }
 @Test void anOldContactWhoFirstBecomesAMemberDuringWindowIsIncluded(){
  var r=row();r.put("sourceCreatedAt","2021-01-01T00:00:00+08:00");discovery.accept(body(r));assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));
 }
 @Test void oldSourceRecordsOutsideWindowNeverEnterImport(){
  var r=row();r.put("sourceCreatedAt","2020-01-01T00:00:00+08:00");r.put("firstCardAt","2021-01-01T00:00:00+08:00");
  assertEquals(Map.of("OUT_OF_WINDOW",1),discovery.accept(body(r)).get("counts"));assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_member_discovery"));
 }
 @Test void samePhoneImportedIdentitiesAreHeldAndNeverMerged(){
  String pid=profile("13900008601","ku52:1031:123",true,"已有会员");discovery.accept(body(row()));
  assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));assertEquals("REVIEW",receipt("ku52:1030:98760001"));
  assertEquals("PHONE_IDENTITY_CONFLICT",d.one("SELECT review_reason FROM ku52_member_discovery").get("reviewReason"));
  assertEquals("已有会员",d.one("SELECT name FROM customer_profile WHERE id=?",pid).get("name"));
 }
 @Test void matchingUnimportedContactCanBeLinkedWithoutOverwritingItsHomeOrNotes(){
  String pid=profile("13900008601",null,false,"增量测试甲");discovery.accept(body(row()));
  assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));assertEquals("LINKED",receipt("ku52:1030:98760001"));
  assertEquals(pid,d.one("SELECT customer_profile_id FROM customer_import_key").get("customerProfileId"));
  var p=d.one("SELECT * FROM customer_profile WHERE id=?",pid);assertEquals("yuyao",p.get("originalStoreId"));assertEquals("保留原备注",p.get("sharedNote"));
 }
 @Test void knownSourceDoesNotOverwriteStaffChangesOrVerifiedOwnership(){
  String pid=profile("13900008601","ku52:1030:98760001",true,"人工确认姓名");discovery.accept(body(row()));
  assertEquals("KNOWN",receipt("ku52:1030:98760001"));assertEquals("人工确认姓名",d.one("SELECT name FROM customer_profile WHERE id=?",pid).get("name"));
  assertEquals(0,discovery.overview().get("needsReview"));
 }
 @Test void changedSourcePhoneDoesNotHijackExistingMember(){
  String pid=profile("13900008602","ku52:1030:98760001",true,"已有会员");discovery.accept(body(row()));
  assertEquals("REVIEW",receipt("ku52:1030:98760001"));assertEquals("13900008602",d.one("SELECT phone FROM customer_profile WHERE id=?",pid).get("phone"));
 }
 @Test void missingTimeAndMarkedPhoneRemainExplicitReviewRecords(){
  var r=row();r.put("sourceCreatedAt","");r.put("firstCardAt","");discovery.accept(body(r));assertEquals("REVIEW",receipt("ku52:1030:98760001"));
  r.put("sourceMember","98760002");r.put("sourceCreatedAt","2026-12-01T00:00:00+08:00");r.put("phone","13900008601!");discovery.accept(body(r));
  assertEquals(0,d.count("SELECT COUNT(*) FROM customer_profile"));assertEquals(2,d.count("SELECT COUNT(*) FROM ku52_member_discovery"));
 }
 @Test void noPhoneHasSourceIdentityButCannotReceiveAnInventedSyncNumber(){
  var r=row();r.put("phone","");discovery.accept(body(r));
  assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile WHERE phone IS NULL"));assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_sync_job"));
  assertEquals("UNKNOWN",d.one("SELECT phone_status FROM customer_contact").get("phoneStatus"));
 }
 @Test void nonmemberEvidenceDoesNotCreateVerifiedMembership(){
  var r=row();r.put("haveCardCode","10");discovery.accept(body(r));assertEquals(0,d.count("SELECT COUNT(*) FROM customer_profile"));assertEquals("REVIEW",receipt("ku52:1030:98760001"));
 }
 @Test void aFailedBatchRollsBackItsPartialImports(){
  var bad=row();bad.put("sourceMember","98760002");bad.put("storeId","not-a-store");
  var in=new LinkedHashMap<>(body(row()));in.put("members",List.of(row(),bad));assertThrows(RuntimeException.class,()->discovery.accept(in));
  assertEquals(0,d.count("SELECT COUNT(*) FROM customer_profile"));assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_member_discovery"));
 }
 @Test void internalEndpointsRequireExistingSyncKeyAndPaginateReviews()throws Exception{
  mvc.perform(post("/api/internal/ku52-sync/discovery/status")).andExpect(status().isForbidden());
  discovery.accept(body(row()));
  mvc.perform(post("/api/internal/ku52-sync/discovery/reviews").header("X-YHT-Sync-Key","discovery-fixture-key-more-than-thirty-two-characters").contentType("application/json").content("{\"page\":1,\"pageSize\":1}"))
   .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].reviewReason").value("FIRST_RECHARGE_UNVERIFIED"));
 }
 @Test void timezoneAndFutureWindowMustBeExplicit(){
  var in=new LinkedHashMap<>(body(row()));in.put("from","2026-11-10T00:00:00");assertThrows(RuntimeException.class,()->discovery.accept(in));
  in.put("from","2026-12-12T00:00:00+08:00");assertThrows(RuntimeException.class,()->discovery.accept(in));
 }
}
