package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Membership evidence must update old WeChat sessions without changing financial ownership. */
@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_ku52_membership;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local","app.member-data.source=KU52",
    "app.data-dir=target/isolated-ku52-membership","app.jwt-secret=membership-tests-only-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false","app.wechat.app-id=","app.wechat.secret=",
    "app.ku52.sync-token=membership-fixture-more-than-thirty-two-characters",
    "app.ku52.scan-initial-delay-ms=3600000"
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Ku52MembershipIntegrationTest {
    @Autowired Data d; @Autowired Ku52MemberSync sync; @Autowired CustomerProfiles profiles;
    @Autowired MemberWallets wallets; @Autowired AuthService auth; @Autowired PlatformTransactionManager tm;
    @Autowired MockMvc mvc; @Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    String customer,identity,token;
    @BeforeAll void disableSchedules(){scheduler.destroy();}
    @BeforeEach void setup(){
        for(String table:List.of("member_service_binding","member_wallet_entry","member_wallet","store_customer","customer_profile","customer_identity"))d.update("DELETE FROM "+table);
        var session=auth.customerSession("ku52-membership-fixture",false);token=str(session,"token");
        identity=str(d.one("SELECT id FROM customer_identity WHERE openid='ku52-membership-fixture'"),"id");
        new TransactionTemplate(tm).execute(status->profiles.bind(identity,"13900008001","已授权客户",CustomerProfiles.digest(id())));
        customer=str(account(),"customerProfileId");
        assertFalse(member(customer));assertEquals("NEW_PROFILE",account().get("membershipLinkRule"));
    }
    Map<String,Object> account(){return d.one("SELECT * FROM customer_account WHERE identity_id=?",identity);}
    boolean member(String pid){return bool(d.one("SELECT member_verified FROM customer_profile WHERE id=?",pid),"memberVerified");}
    int confirmations(){return d.count("SELECT COUNT(*) FROM audit_log WHERE action='customer.member-source-confirm' AND target_id=?",customer);}
    @SuppressWarnings("unchecked") Map<String,Object> job(String pid){
        sync.touch(pid);d.update("UPDATE ku52_sync_job SET next_due=-1,lease_until=0 WHERE customer_profile_id=?",pid);
        var job=(Map<String,Object>)sync.claim().get("job");assertEquals(pid,job.get("customerProfileId"));return job;
    }
    Map<String,Object> snapshot(String pid,long amount){
        var in=new LinkedHashMap<>(job(pid));
        in.putAll(Map.of("state","READY","phone",str(d.one("SELECT phone FROM customer_profile WHERE id=?",pid),"phone"),
            "observedAt",now(),"cardsComplete",true,"historyComplete",false,"cardCount",1,"sourceTotalFen",amount));
        in.put("cards",List.of(Map.of("sourceKey","card-"+pid,"storeId","yuyao","memberNumber","member-"+pid,
            "cardNumber","number-"+pid,"label","酷鼠储值卡","balanceFen",amount,"discount",70,"validity","2027-07-23")));
        in.put("orders",List.of(Map.of("sourceKey","order-"+pid,"storeId","yuyao","referenceNo","receipt-"+pid,
            "projectName","历史养护","paidFen",12500,"businessAt","2026-11-01T12:00:00+08:00","status","RECORDED")));
        return in;
    }
    Map<String,Object> snapshot(long amount){return snapshot(customer,amount);}
    void oldSnapshot(){
        sync.complete(snapshot(601800));
        d.update("UPDATE customer_profile SET member_verified=FALSE WHERE id=?",customer);
        d.update("UPDATE customer_account SET membership_link_rule='NEW_PROFILE' WHERE identity_id=?",identity);
        d.update("DELETE FROM audit_log WHERE action='customer.member-source-confirm'");
    }
    Map<String,Object> api(String path)throws Exception{
        var response=mvc.perform(get(path).header("Authorization","Bearer "+token)).andReturn().getResponse();
        String content=response.getContentAsString(StandardCharsets.UTF_8);assertEquals(200,response.getStatus(),content);return d.object(content);
    }
    String anotherProfile(String phone){
        String pid=id();d.update("INSERT INTO customer_profile VALUES(?,?,?,?,?,?,?,?,?)",pid,phone,"另一档案",false,"","yuyao","保留备注",null,now());return pid;
    }
    @Test void successfulCardPromotesExistingWechatAccountAndAdminMembershipFilter()throws Exception{
        var before=account();sync.complete(snapshot(601800));
        assertTrue(member(customer));assertEquals("PHONE_MATCH",account().get("membershipLinkRule"));
        assertEquals(customer,account().get("customerProfileId"));assertEquals(before.get("phoneVerifiedAt"),account().get("phoneVerifiedAt"));
        assertEquals(before.get("authorizedPhone"),account().get("authorizedPhone"));
        var profile=api("/api/me/profile");assertTrue(bool(profile,"memberVerified"));assertEquals("MEMBER",profile.get("memberStatus"));assertEquals("LINKED",profile.get("memberLinkStatus"));
        assertTrue(bool(api("/api/me/wallets"),"memberVerified"));
        assertEquals(1,new CustomerDirectory(d).list("",Map.of("member","MEMBER")).get("total"));
        assertEquals(0,new CustomerDirectory(d).list("",Map.of("member","NON_MEMBER")).get("total"));assertEquals(1,confirmations());
    }
    @Test void zeroBalanceCardStillProvesMembership(){
        sync.complete(snapshot(0));assertTrue(member(customer));assertTrue(bool(profiles.get(identity),"memberVerified"));
        assertEquals(0L,((Number)wallets.own(identity).get("totalFen")).longValue());
    }
    @Test void successfulEmptyCardListAndConsumptionDoNotProveMembership(){
        var in=snapshot(0);in.put("cards",List.of());in.put("cardCount",0);sync.complete(in);
        assertFalse(member(customer));assertFalse(bool(profiles.get(identity),"memberVerified"));assertEquals(0,confirmations());
        assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_consumption_record WHERE customer_profile_id=?",customer));
    }
    @Test void invalidTotalRollsBackBothCardsAndMembership(){
        var in=snapshot(601800);in.put("sourceTotalFen",1);assertThrows(ResponseStatusException.class,()->sync.complete(in));
        assertFalse(member(customer));assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_member_card"));assertEquals(0,confirmations());
    }
    @Test void incompleteCardSnapshotCannotConfirmMembership(){
        var in=snapshot(601800);in.put("cardsComplete",false);assertThrows(ResponseStatusException.class,()->sync.complete(in));assertFalse(member(customer));
    }
    @Test void wrongPhoneCannotConfirmMembership(){
        var in=snapshot(601800);in.put("phone","13900008002");assertThrows(ResponseStatusException.class,()->sync.complete(in));assertFalse(member(customer));
    }
    @Test void invalidConsumptionRollsBackEarlierCardWrites(){
        var in=snapshot(601800);in.put("orders",List.of(Map.of("sourceKey","bad-order","storeId","yuyao","referenceNo","bad",
            "projectName","错误记录","paidFen",12500,"businessAt","not-a-date","status","RECORDED")));
        assertThrows(ResponseStatusException.class,()->sync.complete(in));assertFalse(member(customer));
        assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_member_card"));assertEquals(0,confirmations());
    }
    @Test void cardOwnedByAnotherProfileIsNotMovedOrUsedAsEvidence(){
        String other=anotherProfile("13900008002");sync.complete(snapshot(other,32100));
        var otherCard=d.one("SELECT * FROM ku52_member_card WHERE customer_profile_id=?",other);var in=snapshot(32100);
        in.put("cards",List.of(Map.of("sourceKey",str(otherCard,"sourceKey"),"storeId","yuyao","memberNumber","wrong-owner",
            "cardNumber",str(otherCard,"cardNumber"),"label","错误归属","balanceFen",32100)));
        assertThrows(ResponseStatusException.class,()->sync.complete(in));assertFalse(member(customer));
        assertEquals(otherCard,d.one("SELECT * FROM ku52_member_card WHERE customer_profile_id=?",other));
    }
    @Test void existingSuccessfulSnapshotsRepairInAnIdempotentBatchWithoutChangingFundsOrContacts(){
        oldSnapshot();d.update("UPDATE customer_profile SET member_grade='原等级',original_store_id='bai-le-men',shared_note='保留原记录' WHERE id=?",customer);
        var before=new LinkedHashMap<>(d.one("SELECT * FROM customer_profile WHERE id=?",customer));before.remove("memberVerified");
        var cards=d.rows("SELECT * FROM ku52_member_card");var orders=d.rows("SELECT * FROM ku52_consumption_record");var jobs=d.rows("SELECT * FROM ku52_sync_job");
        assertEquals(1,sync.reconcileMemberships());assertEquals(0,sync.reconcileMemberships());assertEquals(1,confirmations());
        var after=new LinkedHashMap<>(d.one("SELECT * FROM customer_profile WHERE id=?",customer));after.remove("memberVerified");assertEquals(before,after);
        assertEquals(cards,d.rows("SELECT * FROM ku52_member_card"));assertEquals(orders,d.rows("SELECT * FROM ku52_consumption_record"));assertEquals(jobs,d.rows("SELECT * FROM ku52_sync_job"));
        assertEquals("PHONE_MATCH",account().get("membershipLinkRule"));assertEquals("bai-le-men",profiles.get(identity).get("memberStoreId"));
    }
    @Test void sameExistingTokenRepairsMembershipOnTheNextProfileRead()throws Exception{
        oldSnapshot();assertTrue(bool(api("/api/me/profile"),"memberVerified"));assertEquals(1,confirmations());
        assertEquals(customer,account().get("customerProfileId"));assertEquals(1,d.count("SELECT COUNT(*) FROM customer_identity"));
    }
    @Test void walletReadRepairsOldMembershipWithoutWaitingForScheduler()throws Exception{
        oldSnapshot();var result=api("/api/me/wallets");assertTrue(bool(result,"memberVerified"));assertTrue(member(customer));assertEquals(1,confirmations());
    }
    @Test void automaticScanRepairsExistingMembershipWithoutAnyCustomerClick(){
        oldSnapshot();sync.scanCustomers();assertTrue(member(customer));assertEquals("PHONE_MATCH",account().get("membershipLinkRule"));assertEquals(1,confirmations());
    }
    @Test void concurrentProfileReadsConfirmOnceAndKeepFinancialRows()throws Exception{
        oldSnapshot();var ready=new CountDownLatch(6);var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(6);
        try{
            var results=new ArrayList<Future<Map<String,Object>>>();
            for(int i=0;i<6;i++)results.add(pool.submit(()->{ready.countDown();assertTrue(start.await(5,TimeUnit.SECONDS));return profiles.get(identity);}));
            assertTrue(ready.await(5,TimeUnit.SECONDS));start.countDown();
            for(var result:results)assertTrue(bool(result.get(15,TimeUnit.SECONDS),"memberVerified"));
        }finally{start.countDown();pool.shutdownNow();}
        assertEquals(1,confirmations());assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_member_card"));assertEquals(1,d.count("SELECT COUNT(*) FROM ku52_consumption_record"));
    }
    @Test void firstProfileReadAfterLateRelinkAlsoSeesOldSourceMembership()throws Exception{
        String placeholder=customer,imported=anotherProfile("+8613900008001");customer=imported;
        sync.complete(snapshot(601800));d.update("UPDATE customer_profile SET member_verified=FALSE WHERE id=?",imported);
        // Reproduce an old session which still points to the pre-import placeholder.
        d.update("UPDATE customer_account SET customer_profile_id=?,membership_link_rule='NEW_PROFILE' WHERE identity_id=?",placeholder,identity);
        var profile=api("/api/me/profile");assertTrue(bool(profile,"memberVerified"));assertEquals(imported,account().get("customerProfileId"));
        assertFalse(member(placeholder));assertTrue(member(imported));
    }
    @Test void sourceCardWithoutSuccessfulSnapshotDoesNotAutoConfirm(){
        sync.touch(customer);
        d.update("INSERT INTO ku52_member_card VALUES(?,?,?,?,?,?,?,?,?,?,?)","ku52-unverified",customer,"unverified","yuyao","m","c","待核实卡",1,100,"",now());
        assertEquals(0,sync.reconcileMemberships());assertFalse(bool(profiles.get(identity),"memberVerified"));
    }
    @Test void laterLoginFailureAndNoMatchDoNotDemoteKnownMembers(){
        sync.complete(snapshot(601800));
        for(String state:List.of("LOGIN_REQUIRED","NO_MATCH","ERROR")){
            var in=job(customer);in.put("state",state);sync.complete(in);assertTrue(member(customer));
            assertTrue(bool(profiles.get(identity),"memberVerified"));var result=wallets.own(identity);
            assertNull(result.get("totalFen"));assertFalse(bool(result,"balanceCurrent"));
            assertEquals(601800L,((Number)d.object(((List<?>)result.get("accounts")).get(0)).get("balanceFen")).longValue());
        }
    }
    @Test void laterEmptyCardSnapshotDoesNotRevokeConfirmedMembership(){
        sync.complete(snapshot(601800));var empty=snapshot(0);empty.put("cards",List.of());empty.put("cardCount",0);sync.complete(empty);
        assertTrue(member(customer));assertTrue(bool(profiles.get(identity),"memberVerified"));assertEquals(1,confirmations());
    }
    @Test void loginFailureWithoutSourceCardsDoesNotPromote(){
        var in=job(customer);in.put("state","LOGIN_REQUIRED");sync.complete(in);assertEquals(0,sync.reconcileMemberships());assertFalse(member(customer));
    }
    @Test void ambiguousPhoneStillRequiresReviewAndNeverExposesBalances(){
        anotherProfile("13900008001!");sync.complete(snapshot(601800));assertTrue(member(customer));
        var profile=profiles.get(identity);assertFalse(bool(profile,"memberVerified"));assertEquals("REVIEW_REQUIRED",profile.get("memberLinkStatus"));
        assertEquals(customer,account().get("customerProfileId"));assertEquals(409,assertThrows(ResponseStatusException.class,()->wallets.own(identity)).getStatusCode().value());
        assertEquals(customer,d.one("SELECT customer_profile_id FROM ku52_member_card").get("customerProfileId"));
    }
    @Test void sourceMembershipDoesNotGrantAnUnauthorisedWechatAccountAccess(){
        sync.complete(snapshot(601800));d.update("UPDATE customer_account SET phone_verified_at=NULL,authorized_phone='' WHERE identity_id=?",identity);
        var profile=profiles.get(identity);assertFalse(bool(profile,"memberVerified"));assertEquals("PHONE_REQUIRED",profile.get("memberLinkStatus"));
        assertThrows(ResponseStatusException.class,()->wallets.own(identity));assertTrue(member(customer));
    }
    @Test void localAccountingModeDoesNotPromoteFromHistoricalSourceCards(){
        oldSnapshot();var local=new Ku52MemberSync(d,tm,new MemberDataSource("LOCAL","local"),"fixture-key-more-than-thirty-two-characters","03:00",300);
        assertEquals(0,local.reconcileMemberships());assertFalse(local.reconcileMembership(customer));local.reconcileIdentityMembership(identity);assertFalse(member(customer));
    }
}
