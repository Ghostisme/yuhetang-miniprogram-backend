package com.yuwatang.reservation;

import java.time.*;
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
    "spring.datasource.url=jdbc:h2:mem:yht_ku52_daily;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local","app.member-data.source=KU52",
    "app.data-dir=target/isolated-ku52-daily","app.jwt-secret=daily-sync-tests-only-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false","app.wechat.app-id=","app.wechat.secret=",
    "app.ku52.sync-token=daily-fixture-key-more-than-thirty-two-characters","app.ku52.scan-initial-delay-ms=3600000"
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Ku52DailySyncIntegrationTest {
    @Autowired Data d; @Autowired Ku52MemberSync sync; @Autowired MockMvc mvc;
    @Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    @BeforeAll void stopOtherJobs(){scheduler.destroy();}
    @BeforeEach void clean(){d.update("DELETE FROM customer_profile");}
    String profile(String phone,boolean member){
        String customer=id();d.update("INSERT INTO customer_profile VALUES(?,?,?,?,?,?,?,?,?)",customer,phone,"每日同步测试",member,"","yuyao","","import-fixture-"+customer,now());return customer;
    }
    @SuppressWarnings("unchecked") Map<String,Object> claim(){return (Map<String,Object>)sync.claim().get("job");}
    Map<String,Object> snapshot(Map<String,Object> job){
        var data=new LinkedHashMap<>(job);data.putAll(Map.of("state","READY","phone","13900007201","observedAt",now(),"cardsComplete",true,"historyComplete",false,"cardCount",1,"sourceTotalFen",6018));
        data.put("cards",List.of(Map.of("sourceKey","daily-card","storeId","yuyao","memberNumber","daily-member","cardNumber","daily-number","label","测试卡","balanceFen",6018,"discount",70,"validity","2027-07-23")));
        data.put("orders",List.of(Map.of("sourceKey","daily-order","storeId","yuyao","referenceNo","daily-order-number","projectName","测试消费","paidFen",850,"businessAt","2026-11-01T15:00:00+08:00","status","RECORDED")));
        return data;
    }
    long due(String customer){return ((Number)d.one("SELECT next_due FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("nextDue")).longValue();}
    void makeDue(String customer){d.update("UPDATE ku52_sync_job SET next_due=0 WHERE customer_profile_id=?",customer);}

    @Test void backgroundScanQueuesEveryPhoneWithoutPageVisitsOrMembershipAssumptions(){
        String imported=profile("13900007201",true),unverified=profile("13900007202",false);profile("",true);profile(null,true);
        assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_sync_job"));sync.scanCustomers();
        assertEquals(2,d.count("SELECT COUNT(*) FROM ku52_sync_job"));
        assertEquals(0,due(imported));assertEquals(0,due(unverified));assertEquals(0,sync.enqueueCustomers());
    }
    @Test void workerClaimAlsoSeedsQueueAfterRestartWithoutWaitingForPageOrScanner(){
        String customer=profile("13900007201",true);assertEquals(customer,claim().get("customerProfileId"));assertTrue(claim().isEmpty());
    }
    @Test void rescanningPreservesLiveLeaseAndAlreadyScheduledDate(){
        String customer=profile("13900007201",true);var job=claim();Object lease=d.one("SELECT lease_token FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("leaseToken");
        sync.scanCustomers();assertEquals(lease,d.one("SELECT lease_token FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("leaseToken"));
        sync.complete(snapshot(job));long next=due(customer);sync.scanCustomers();assertEquals(next,due(customer));assertTrue(claim().isEmpty());
    }
    @Test void dailyTimeUsesShanghaiCalendarIncludingExactlyAtCutoff(){
        assertEquals(Instant.parse("2026-11-26T19:00:00Z"),sync.nextDaily(Instant.parse("2026-11-26T18:59:59Z")));
        assertEquals(Instant.parse("2026-11-27T19:00:00Z"),sync.nextDaily(Instant.parse("2026-11-26T19:00:00Z")));
        assertEquals(Instant.parse("2027-01-01T19:00:00Z"),sync.nextDaily(Instant.parse("2027-01-01T00:00:00Z")));
    }
    @Test void successfulDataSchedulesNextDailyRunAndMakesBothResourcesAvailable(){
        String customer=profile("13900007201",true);sync.complete(snapshot(claim()));
        var status=sync.status(customer);assertTrue(bool(status,"automatic"));assertEquals("DAILY",status.get("schedule"));
        assertEquals("03:00",status.get("dailyTime"));assertEquals("Asia/Shanghai",status.get("timezone"));assertEquals(86400,status.get("intervalSeconds"));
        assertEquals(3,Instant.ofEpochMilli(due(customer)).atZone(ZONE).getHour());assertTrue(due(customer)>System.currentTimeMillis());
        assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_member_card WHERE customer_profile_id=?",customer));
        assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_consumption_record WHERE customer_profile_id=?",customer));
        assertEquals(1,sync.overview().get("lastSuccessCount"));assertTrue(claim().isEmpty());
    }
    @Test void transientErrorsRetryInFiveMinutesAndRetainBalancesAndOrders(){
        String customer=profile("13900007201",true);sync.complete(snapshot(claim()));String last=str(sync.status(customer),"lastSuccess");
        makeDue(customer);var job=claim();job.put("state","ERROR");long before=System.currentTimeMillis();sync.complete(job);
        assertTrue(due(customer)>=before+300000&&due(customer)<=System.currentTimeMillis()+300000);
        assertEquals(last,sync.status(customer).get("lastSuccess"));
        assertEquals(6018,((Number)d.one("SELECT balance_fen FROM ku52_member_card WHERE customer_profile_id=?",customer).get("balanceFen")).intValue());
        assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_consumption_record"));
    }
    @Test void missingSourceMatchRetriesNextDayWithoutDeletingPreviousResults(){
        String customer=profile("13900007201",true);sync.complete(snapshot(claim()));makeDue(customer);var job=claim();job.put("state","NO_MATCH");sync.complete(job);
        assertEquals(3,Instant.ofEpochMilli(due(customer)).atZone(ZONE).getHour());assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_member_card"));
    }
    @Test void expiredLoginBacksOffAndRetainsLastSuccessfulData(){
        String customer=profile("13900007201",true);sync.complete(snapshot(claim()));makeDue(customer);var job=claim();job.put("state","LOGIN_REQUIRED");long before=System.currentTimeMillis();sync.complete(job);
        assertTrue(due(customer)>=before+1800000);assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_member_card"));
    }
    @Test void interruptedWorkerLeaseExpiresAndDailyQueueCatchesUp(){
        String customer=profile("13900007201",true);var old=claim();
        d.update("UPDATE ku52_sync_job SET lease_until=1 WHERE customer_profile_id=?",customer);var next=claim();
        assertNotEquals(old.get("leaseToken"),next.get("leaseToken"));assertThrows(Exception.class,()->sync.complete(snapshot(old)));sync.complete(snapshot(next));
    }
    @Test void laterImportsEnterOnNextScanWithoutResettingCompletedJobs(){
        String first=profile("13900007201",true);sync.complete(snapshot(claim()));long next=due(first);String later=profile("13900007202",true);
        sync.scanCustomers();assertEquals(next,due(first));assertEquals(later,claim().get("customerProfileId"));
    }
    @Test void queueOverviewIsCredentialProtectedAndDoesNotExposePhoneOrIdentity()throws Exception{
        profile("13900007201",true);mvc.perform(post("/api/internal/ku52-sync/status")).andExpect(status().isForbidden());
        mvc.perform(post("/api/internal/ku52-sync/claim").header("X-YHT-Sync-Key","wrong")).andExpect(status().isForbidden());
        assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_sync_job"));
        mvc.perform(post("/api/internal/ku52-sync/status").header("X-YHT-Sync-Key",sync.token)).andExpect(status().isOk()).andExpect(jsonPath("eligible").value(1)).andExpect(jsonPath("schedule").value("DAILY")).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("13900007201"))));
    }
    @Test void firstInteractiveLookupGoesAheadOfUntouchedDailyJobs(){
        for(int i=0;i<25;i++)profile("139000073"+String.format("%02d",i),false);
        String customer=profile("13900007201",true);sync.scanCustomers();sync.touch(customer);
        assertEquals(-1,due(customer));assertTrue(bool(sync.status(customer),"priorityQueued"));
        assertEquals(customer,claim().get("customerProfileId"));
        assertFalse(bool(sync.status(customer),"priorityQueued"));
    }
    @Test void ordinaryPollingDoesNotChangeSuccessfulDailyScheduleOrErrorBackoff(){
        String customer=profile("13900007201",true);sync.complete(snapshot(claim()));long daily=due(customer);
        sync.touch(customer);sync.touch(customer);assertEquals(daily,due(customer));
        makeDue(customer);var job=claim();job.put("state","ERROR");sync.complete(job);long retry=due(customer);
        sync.touch(customer);assertEquals(retry,due(customer));
    }
    @Test void explicitRefreshGetsPriorityButCannotReplaceActiveLease(){
        String customer=profile("13900007201",true);var job=claim();String token=str(job,"leaseToken");
        sync.requestRefresh(customer);assertEquals(token,d.one("SELECT lease_token FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("leaseToken"));
        sync.complete(snapshot(job));d.update("UPDATE ku52_sync_job SET last_attempt=? WHERE customer_profile_id=?",OffsetDateTime.now(ZONE).minusMinutes(1).toString(),customer);
        sync.requestRefresh(customer);assertEquals(-1,due(customer));assertTrue(bool(sync.status(customer),"priorityQueued"));
    }
    @Test void refreshingJustCompletedJobKeepsThirtySecondCooldown(){
        String customer=profile("13900007201",true);sync.complete(snapshot(claim()));long daily=due(customer);
        sync.requestRefresh(customer);assertEquals(daily,due(customer));
    }
}
