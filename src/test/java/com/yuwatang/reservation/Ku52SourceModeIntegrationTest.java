package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_ku52_authority;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local","app.member-data.source=KU52",
    "app.data-dir=target/isolated-ku52-authority","app.jwt-secret=source-tests-only-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false","app.wechat.app-id=","app.wechat.secret=",
    "app.ku52.sync-token=fixture-key-more-than-thirty-two-characters","app.wechat.service-app-id=source-fixture"
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Ku52SourceModeIntegrationTest {
    @Autowired Data d; @Autowired Ku52MemberSync sync; @Autowired MemberWallets wallets;
    @Autowired ConsumptionRecords consumption; @Autowired AuthService auth; @Autowired CustomerProfiles profiles;
    @Autowired MemberServiceMessages messages; @Autowired MockMvc mvc;
    @Autowired PlatformTransactionManager tm; @Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    String customer,identity,token,localWallet,hq,manager,other;
    @BeforeAll void noJobs(){scheduler.destroy();}
    @BeforeEach void setup(){
        for(String table:List.of("member_service_binding","member_wallet_entry","member_wallet","store_customer","customer_profile","customer_identity"))d.update("DELETE FROM "+table);
        customer=id();String time=now();
        d.update("INSERT INTO customer_profile VALUES(?,?,?,?,?,?,?,?,?)",customer,"13900007001","源数据测试",true,"","yuyao","","",time);
        var session=auth.customerSession("source-fixture",false);token=str(session,"token");identity=str(d.one("SELECT id FROM customer_identity WHERE openid='source-fixture'"),"id");
        new TransactionTemplate(tm).execute(status->profiles.bind(identity,"13900007001","源数据测试",CustomerProfiles.digest(id())));
        d.update("INSERT INTO store_customer VALUES(?,?,?,?,?)","yuyao",customer,"","IMPORT",null);
        localWallet=id();d.update("INSERT INTO member_wallet VALUES(?,?,?,?,?,?,?,?,?,?)",localWallet,customer,"yuyao","card-fixture","本地保留账户",990000,1,time,time,time);
        hq=auth.token("hq","ADMIN",0);manager=auth.token("yuyao-manager","ADMIN",0);other=auth.token("bai-manager","ADMIN",0);
    }
    @SuppressWarnings("unchecked") Map<String,Object> job(){return (Map<String,Object>)sync.claim().get("job");}
    @SuppressWarnings("unchecked") List<Map<String,Object>> rows(Map<String,Object> result,String key){return (List<Map<String,Object>>)result.get(key);}
    Map<String,Object> snapshot(){
        sync.touch(customer);var out=new LinkedHashMap<>(job());out.putAll(Map.of("state","READY","phone","13900007001","observedAt",now(),"cardsComplete",true,"historyComplete",false,"cardCount",1,"sourceTotalFen",601800));
        out.put("cards",List.of(Map.of("sourceKey","card-key","storeId","yuyao","memberNumber","member-fixture","cardNumber","card-fixture","label","七折卡","balanceFen",601800,"discount",70,"validity","2027-07-23")));
        out.put("orders",List.of(Map.of("sourceKey","order-key","storeId","yuyao","referenceNo","order-fixture","projectName","测试消费","paidFen",32500,"businessAt","2025-10-09T15:00:00+08:00","status","RECORDED")));
        return out;
    }
    Map<String,Object> json(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req,String bearer,Object body,int code)throws Exception{
        if(bearer!=null)req.header("Authorization","Bearer "+bearer);if(body!=null)req.contentType("application/json").content(d.stringify(body));
        var response=mvc.perform(req).andReturn().getResponse();String text=response.getContentAsString(StandardCharsets.UTF_8);assertEquals(code,response.getStatus(),text);return d.object(text);
    }
    @Test void productionDefaultsToSourceAndModeMustBeExplicitlyValid(){
        assertTrue(new MemberDataSource("AUTO","production").ku52());assertFalse(new MemberDataSource("AUTO","local").ku52());
        assertFalse(new MemberDataSource("LOCAL","production").ku52());assertThrows(IllegalArgumentException.class,()->new MemberDataSource("MIXED","production"));
    }
    @Test void sourceCardsWinWithoutMixingOrChangingLocalFunds(){
        sync.complete(snapshot());var result=wallets.own(identity);
        assertEquals("KU52",result.get("dataSource"));assertEquals("KU52_ONLY",result.get("balanceScope"));assertFalse(bool(result,"localMaintenanceEnabled"));
        assertEquals(601800L,((Number)result.get("totalFen")).longValue());assertEquals(1,rows(result,"accounts").size());
        assertEquals("member-fixture",rows(result,"accounts").get(0).get("memberNumber"));
        assertEquals(990000L,((Number)d.one("SELECT balance_fen FROM member_wallet WHERE id=?",localWallet).get("balanceFen")).longValue());
    }
    @Test void pendingOrFailedSourceIsUnknownNeverZero(){
        assertFalse(bool(wallets.own(identity),"balanceKnown"));assertNull(wallets.own(identity).get("totalFen"));
        var j=job();j.put("state","ERROR");sync.complete(j);assertNull(wallets.own(identity).get("totalFen"));assertEquals("ERROR",sync.status(customer).get("state"));
    }
    @Test void verifiedEmptySourceSnapshotCanReportKnownZero(){
        var in=snapshot();in.put("cards",List.of());in.put("cardCount",0);in.put("sourceTotalFen",0);sync.complete(in);
        assertTrue(bool(wallets.own(identity),"balanceKnown"));assertEquals(0L,((Number)wallets.own(identity).get("totalFen")).longValue());
    }
    @Test void failedRefreshPreservesLastSuccessfulSourceBalance(){
        sync.complete(snapshot());d.update("UPDATE ku52_sync_job SET next_due=0 WHERE customer_profile_id=?",customer);
        var j=job();j.put("state","LOGIN_REQUIRED");sync.complete(j);var result=wallets.own(identity);
        assertNull(result.get("totalFen"));assertFalse(bool(result,"balanceCurrent"));
        assertEquals(601800L,number(rows(result,"accounts").get(0),"balanceFen"));assertEquals("LOGIN_REQUIRED",sync.status(customer).get("state"));
    }
    static long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    @Test void headquartersCardResolvesUnmappedCustomerWithoutCreatingABranchOrChangingWallet()throws Exception{
        d.update("UPDATE customer_profile SET member_verified=FALSE,original_store_id=NULL WHERE id=?",customer);
        d.update("DELETE FROM store_customer WHERE customer_profile_id=?",customer);
        var failed=snapshot();failed.put("state","ERROR");failed.put("errorCode","SOURCE_STORE_UNMAPPED");sync.complete(failed);
        var directory="/api/admin/customers";var path=directory+"/"+customer;
        var pending=json(get(directory).param("search","139 0000 7001"),hq,null,200);
        var pendingRow=rows(pending,"items").get(0);assertFalse(bool(pendingRow,"memberVerified"));assertTrue(bool(pendingRow,"memberSourcePending"));
        assertEquals(0,number(json(get(directory).param("search","13900007001").param("member","MEMBER"),hq,null,200),"total"));
        var matching=json(post(path+"/member-matching/preview"),hq,Map.of("phone","139 0000 7001"),200);
        assertTrue(bool(rows(matching,"candidates").get(0),"alreadyLinked"));
        json(get(path+"/wallets"),other,null,404);
        assertTrue(rows(json(get(path+"/wallets"),manager,null,200),"accounts").isEmpty());

        d.update("UPDATE ku52_sync_job SET next_due=-1 WHERE customer_profile_id=?",customer);
        var in=snapshot();var card=new LinkedHashMap<>(rows(in,"cards").get(0));var receipt=new LinkedHashMap<>(rows(in,"orders").get(0));
        String hqScope=Ku52MemberSync.HQ_SCOPE;
        card.putAll(Map.of("sourceKey","headquarters-card","storeId",hqScope,"balanceFen",134801));
        receipt.putAll(Map.of("sourceKey","headquarters-order","storeId",hqScope,"referenceNo","HQ-order-fixture"));
        in.put("cards",List.of(card,rows(in,"cards").get(0)));in.put("orders",List.of(receipt,rows(in,"orders").get(0)));
        in.put("cardCount",2);in.put("sourceTotalFen",736601);
        json(post("/api/internal/ku52-sync/complete").header("X-YHT-Sync-Key","fixture-key-more-than-thirty-two-characters"),null,in,200);

        var owner=json(get("/api/me/wallets"),token,null,200);
        assertEquals(736601,number(owner,"totalFen"));assertTrue(bool(owner,"memberVerified"));
        assertTrue(bool(json(get("/api/me/profile"),token,null,200),"memberVerified"));
        var member=rows(json(get(directory).param("search","+86 139-0000-7001").param("member","MEMBER"),hq,null,200),"items").get(0);
        assertEquals(customer,member.get("id"));assertFalse(bool(member,"memberSourcePending"));
        assertNull(d.one("SELECT original_store_id FROM customer_profile WHERE id=?",customer).get("originalStoreId"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM store WHERE id=? OR name=?",hqScope,Ku52MemberSync.HQ_NAME));
        assertEquals(0,d.count("SELECT COUNT(*) FROM store_customer WHERE customer_profile_id=?",customer));
        assertEquals(990000,number(d.one("SELECT balance_fen FROM member_wallet WHERE id=?",localWallet),"balanceFen"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM member_wallet_entry"));

        var allCards=rows(json(get(path+"/wallets"),hq,null,200),"accounts");
        var hqCard=allCards.stream().filter(r->hqScope.equals(str(r,"storeId"))).findFirst().orElseThrow();
        assertEquals(Ku52MemberSync.HQ_NAME,hqCard.get("storeName"));
        assertEquals(134801,number(hqCard,"balanceFen"));
        assertEquals(allCards.stream().filter(r->hqScope.equals(str(r,"storeId"))).toList(),rows(json(get(path+"/wallets").param("storeId",hqScope),hq,null,200),"accounts"));
        String entryPath="/api/admin/wallets/"+hqCard.get("id")+"/entries";
        json(get(entryPath),hq,null,200);json(get(entryPath),manager,null,404);
        var staff=json(get(path+"/wallets").param("storeId",hqScope),manager,null,200);
        assertEquals(List.of("yuyao"),rows(staff,"accounts").stream().map(r->str(r,"storeId")).toList());
        assertEquals(601800,number(staff,"totalFen"));
        var history=json(get("/api/me/consumption-records").param("storeId",hqScope),token,null,200);
        var entry=rows(history,"items").get(0);assertEquals(Ku52MemberSync.HQ_NAME,entry.get("storeName"));
        assertTrue(rows(history,"stores").stream().anyMatch(r->hqScope.equals(str(r,"id"))));
        json(get("/api/me/consumption-records/"+entry.get("id")),token,null,200);
        assertEquals(1,number(json(get(path+"/consumption-records").param("storeId",hqScope),hq,null,200),"total"));
        var staffHistory=json(get(path+"/consumption-records").param("storeId",hqScope),manager,null,200);
        assertEquals(List.of("yuyao"),rows(staffHistory,"items").stream().map(r->str(r,"storeId")).toList());
        assertFalse(rows(staffHistory,"stores").stream().anyMatch(r->hqScope.equals(str(r,"id"))));
    }
    @Test void headquartersReferenceAlreadyOwnedByAnotherCustomerIsNotMoved(){
        String otherCustomer=id();
        d.update("INSERT INTO customer_profile VALUES(?,?,?,?,?,?,?,?,?)",otherCustomer,null,"其他档案",true,"",null,"",null,now());
        d.update("INSERT INTO ku52_member_card VALUES(?,?,?,?,?,?,?,?,?,?,?)","ku52-other",otherCustomer,"hq-original",null,"hq-member",
            "card-fixture","原卡",100,100,"",now());
        var in=snapshot();var card=new LinkedHashMap<>(rows(in,"cards").get(0));card.put("storeId",Ku52MemberSync.HQ_SCOPE);in.put("cards",List.of(card));
        var conflict=assertThrows(org.springframework.web.server.ResponseStatusException.class,()->sync.complete(in));
        assertEquals(409,conflict.getStatusCode().value());
        assertEquals(otherCustomer,d.one("SELECT customer_profile_id FROM ku52_member_card WHERE id='ku52-other'").get("customerProfileId"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_member_card WHERE customer_profile_id=?",customer));
    }
    @Test void staffCanQueueAnImportedCustomerWhoHasNeverLoggedIntoWechat()throws Exception{
        d.update("DELETE FROM customer_account");json(get("/api/admin/customers/"+customer+"/wallets"),manager,null,200);
        assertEquals(customer,job().get("customerProfileId"));json(get("/api/admin/customers/"+customer+"/wallets"),other,null,404);
    }
    @Test void missingPhoneCannotEnterTheSourceQueue()throws Exception{
        d.update("UPDATE customer_profile SET phone='' WHERE id=?",customer);
        var result=json(get("/api/admin/customers/"+customer+"/wallets"),hq,null,200);
        assertEquals("PHONE_REQUIRED",d.object(result.get("sourceSync")).get("state"));assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_sync_job"));
    }
    @Test void consumptionUsesOnlySourceAndDatesOnlyFilterReturnedData(){
        sync.complete(snapshot());String at=now();
        wallets.insert(new Admin("hq","总部","",Set.of(),Set.of(),true),localWallet,2,"CONSUME",-100L,989900L,"2025-10-09T15:00:00+08:00","order-fixture","fixture",null,id(),id());
        var result=consumption.own(identity,"","","",1);assertEquals(1,result.get("total"));assertEquals("KU52",rows(result,"items").get(0).get("source"));
        assertEquals(32500,((Number)rows(result,"items").get(0).get("paidFen")).intValue());
        Object due=d.one("SELECT next_due FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("nextDue");
        assertEquals(0,consumption.own(identity,"","2026-01-01","2026-12-31",1).get("total"));
        assertEquals(due,d.one("SELECT next_due FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("nextDue"));
        assertThrows(Exception.class,()->consumption.detail(identity,str(d.one("SELECT id FROM member_wallet_entry"),"id")));
    }
    @Test void sourceModeBlocksEveryLocalWriteAndLedgerEndpoint()throws Exception{
        json(post("/api/admin/customers/"+customer+"/wallets"),hq,Map.of(),409);
        json(post("/api/admin/wallets/"+localWallet+"/entries"),hq,Map.of(),409);
        json(post("/api/admin/customers/"+customer+"/consumption-records"),hq,Map.of(),409);
        json(post("/api/admin/consumption-records/fixture/void"),hq,Map.of(),409);
        json(get("/api/admin/wallets/"+localWallet+"/entries"),hq,null,409);
        json(get("/api/me/wallets/"+localWallet+"/entries"),token,null,409);
        assertEquals(1,d.count("SELECT COUNT(*) FROM member_wallet"));assertEquals(0,d.count("SELECT COUNT(*) FROM member_wallet_entry"));
    }
    @Test void refreshIsAuthorizedAndDoesNotStealLiveLeaseOrHammerUpstream()throws Exception{
        json(post("/api/admin/customers/"+customer+"/member-source/refresh"),null,null,401);
        json(post("/api/admin/customers/"+customer+"/member-source/refresh"),other,null,404);
        json(post("/api/admin/customers/"+customer+"/member-source/refresh"),manager,null,200);var j=job();
        Object lease=d.one("SELECT lease_until FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("leaseUntil");
        json(post("/api/me/member-source/refresh"),token,null,200);assertEquals(lease,d.one("SELECT lease_until FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("leaseUntil"));
        j.put("state","ERROR");sync.complete(j);Object due=d.one("SELECT next_due FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("nextDue");
        sync.requestRefresh(customer);assertEquals(due,d.one("SELECT next_due FROM ku52_sync_job WHERE customer_profile_id=?",customer).get("nextDue"));
    }
    @Test void serviceAccountQueriesSourceUnlessContactReplyIsConfigured(){
        sync.complete(snapshot());d.update("INSERT INTO member_service_binding VALUES(?,?,?,?,?,?)","source-fixture","oa-fixture",customer,identity,"13900007001",now());
        assertTrue(messages.balance("oa-fixture",Map.of("balance",Map.of("mode","QUERY"))).contains("6018.00"));assertFalse(messages.balance("oa-fixture",Map.of("balance",Map.of("mode","QUERY"))).contains("9900.00"));
        assertEquals("请咨询门店",messages.balance("oa-fixture",Map.of("balance",Map.of("mode","CONTACT","content","请咨询门店"))));
    }
}
