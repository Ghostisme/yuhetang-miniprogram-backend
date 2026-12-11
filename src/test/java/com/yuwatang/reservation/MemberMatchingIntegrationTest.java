package com.yuwatang.reservation;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_member_matching;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-member-matching","app.jwt-secret=member-matching-tests-only-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-app-id=member-match-test","app.wechat.service-secret=",
    "app.wechat.service-message-token=membermatchtest","app.wechat.service-message-allow-plaintext=true"
})
@AutoConfigureMockMvc
class MemberMatchingIntegrationTest {
    @Autowired Data d;@Autowired MockMvc mvc;@Autowired AuthService auth;
    @Autowired MemberWallets wallets;@Autowired ChatCustomers chat;@Autowired MemberServiceMessages messages;
    @MockitoSpyBean WechatGateway wx;
    String identity,token,hq,manager;
    @BeforeEach void setup(){
        for(String table:List.of("notification_outbox","pms_outbox","appointment_history","appointment","slot_override","chat_message","chat_conversation","member_wallet_entry","member_wallet","dianping_customer_link","store_customer","customer_profile","customer_identity"))d.update("DELETE FROM "+table);
        d.update("UPDATE store SET rules_json=?",d.stringify(Bootstrap.defaultRules()));
        login("matching-fixture");hq=admin("hq");manager=admin("yuyao-manager");
    }
    void login(String openid){token=str(auth.customerSession(openid,false),"token");identity=str(d.one("SELECT id FROM customer_identity WHERE openid=?",openid),"id");}
    String admin(String uid){return auth.token(uid,"ADMIN",integer(d.one("SELECT token_version FROM app_user WHERE id=?",uid),"tokenVersion",0));}
    Map<String,Object> request(MockHttpServletRequestBuilder request,String bearer,Object body,int expected)throws Exception{
        if(bearer!=null)request.header("Authorization","Bearer "+bearer);
        if(body!=null)request.contentType("application/json").content(d.stringify(body));
        var response=mvc.perform(request).andReturn().getResponse();String content=response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected,response.getStatus(),content);return d.object(content);
    }
    Map<String,Object> bind(String code,String phone,String name)throws Exception{
        doReturn(phone).when(wx).phoneNumber(code);
        return request(post("/api/me/profile/phone"),token,Map.of("code",code,"name",name,"consent",true),200);
    }
    String profile(String phone,String name,boolean member,String external){
        String pid=id();d.update("INSERT INTO customer_profile VALUES(?,?,?,?,?,?,?,?,?)",pid,phone.isBlank()?null:phone,name,member,member?"测试会员":"","yuyao","保留原备注",external,now());return pid;
    }
    String linked(){return str(d.one("SELECT customer_profile_id FROM customer_account WHERE identity_id=?",identity),"customerProfileId");}
    @SuppressWarnings("unchecked") List<Map<String,Object>> rows(Map<String,Object> response,String key){return (List<Map<String,Object>>)response.get(key);}
    Map<String,Object> query(String phone,String name,String number){return Map.of("phone",phone,"name",name,"memberNumber",number);}
    Map<String,Object> preview(String pid,Map<String,Object> query)throws Exception{return request(post("/api/admin/customers/"+pid+"/member-matching/preview"),hq,query,200);}
    Map<String,Object> confirmBody(Map<String,Object> query,Map<String,Object> candidate,boolean remember){var body=new LinkedHashMap<>(query);body.put("identityId",candidate.get("identityId"));body.put("previewToken",candidate.get("previewToken"));body.put("verified",true);body.put("reason","客户本人到店，完整卡号和原档案姓名已核实。");body.put("rememberPhone",remember);return body;}
    Map<String,Object> confirm(String pid,Map<String,Object> body,int status)throws Exception{return request(post("/api/admin/customers/"+pid+"/member-matching/confirm"),hq,body,status);}
    Map<String,Object> importFile(List<List<String>> rows,boolean commit,int expected)throws Exception{
        try(var book=new XSSFWorkbook();var bytes=new ByteArrayOutputStream()){
            var sheet=book.createSheet("资料");var header=sheet.createRow(0);var columns=FilesApi.HEADERS.get("members");
            for(int n=0;n<columns.size();n++)header.createCell(n).setCellValue(columns.get(n));
            int n=1;for(var values:rows){var row=sheet.createRow(n++);for(int i=0;i<values.size();i++)row.createCell(i).setCellValue(values.get(i));}
            book.write(bytes);var file=new MockMultipartFile("file","members.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",bytes.toByteArray());
            return request(multipart("/api/admin/imports/members?commit="+commit).file(file),hq,null,expected);
        }
    }
    void card(String pid,String number,String member){d.update("INSERT INTO ku52_member_card VALUES(?,?,?,?,?,?,?,?,?,?,?)","ku52-"+pid,pid,"source-"+pid,"yuyao",member,number,"测试储值卡",123400,70,"2026-2030",now());}
    Map<String,Object> book(String phone,boolean staff)throws Exception{
        var input=new LinkedHashMap<String,Object>();
        input.put("storeId","bai-le-men");input.put("serviceId","moxa");input.put("date",LocalDate.now(ZONE).plusDays(1).toString());input.put("startTime","10:00");input.put("headcount",1);
        input.put("name","预约测试称呼");input.put("phone",phone);input.put("memberClaim","YES");input.put("visitedClaim","NO");input.put("privacyConsent",true);input.put("source","PHONE");
        return request(post(staff?"/api/admin/appointments":"/api/appointments").header("Idempotency-Key",id()),staff?hq:token,input,200);
    }

    @Test void fullWidthAndCountryPrefixMatchUniquelyButDoNotRewriteTheMaster()throws Exception{
        String pid=profile("１３９００００５００１","原登记姓名",true,"legacy-normal");var before=d.one("SELECT * FROM customer_profile WHERE id=?",pid);
        var result=bind("formatted-authorization","+86 13900005001","微信称呼");
        assertTrue(bool(result,"memberVerified"));assertEquals(pid,linked());assertEquals("13900005001",result.get("phone"));assertEquals(before,d.one("SELECT * FROM customer_profile WHERE id=?",pid));
        var candidates=rows(preview(pid,query("13900005001","原登记姓名","")),"candidates");assertEquals(1,candidates.size());assertTrue(bool(candidates.get(0),"alreadyLinked"));
        // Backward compatible with a pre-migration account whose authorization number was implicit.
        d.update("UPDATE customer_account SET authorized_phone='' WHERE identity_id=?",identity);
        assertEquals(1,rows(preview(pid,query("13900005001","原登记姓名","")),"candidates").size());
    }
    @Test void markedNumberStaysPendingEvenWhenItIsTheOnlyCandidate()throws Exception{
        String pid=profile("13900005002!","待核实姓名",true,"marked-one");
        var result=bind("marked-one-code","13900005002","待核实姓名");
        assertEquals("REVIEW_REQUIRED",result.get("memberLinkStatus"));assertTrue(bool(result,"phoneVerified"));assertTrue(bool(result,"complete"));assertFalse(bool(result,"memberVerified"));assertEquals("",linked());
        assertNull(d.one("SELECT customer_profile_id FROM customer_phone_receipt WHERE identity_id=?",identity).get("customerProfileId"));
        assertEquals("13900005002!",d.one("SELECT phone FROM customer_profile WHERE id=?",pid).get("phone"));
        assertDoesNotThrow(()->chat.require(identity));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->wallets.verified(identity)).getStatusCode().value());
        assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));
        var page=request(get("/api/admin/customers"),hq,null,200);
        assertTrue(rows(page,"items").stream().anyMatch(row->pid.equals(str(row,"id"))&&bool(row,"matchReview")));
        assertTrue(rows(page,"items").stream().anyMatch(row->identity.equals(str(row,"id"))&&"REVIEW_REQUIRED".equals(str(row,"memberLinkStatus"))));
    }
    @Test void differentRulesPointingAtDifferentProfilesNeverChooseFirstResult()throws Exception{
        profile("13900005003","甲测试",true,"collision-a");profile("１３９００００５００３","乙测试",true,"collision-b");
        var result=bind("collision-code","13900005003","同名不可猜");assertEquals("",linked());assertEquals("REVIEW_REQUIRED",result.get("memberLinkStatus"));assertEquals(2,d.count("SELECT COUNT(*) FROM customer_profile"));
    }
    @Test void sameNameOrIncompleteWrongIdentifierCannotAuthorizeAClaim()throws Exception{
        String pid=profile("","同名测试",true,"identity-5500");card(pid,"CARD-5500","MEMBER-5500");bind("wrong-number-code","13900005004","同名测试");String old=linked();
        for(var input:List.of(query("13900005004","同名测试",""),query("13900005004","同名测试","5500"),query("13900005004","错误姓名","CARD-5500"))){
            var candidate=rows(preview(pid,input),"candidates").get(0);assertFalse(bool(candidate,"canLink"));confirm(pid,confirmBody(input,candidate,false),409);assertEquals(old,linked());
        }
    }
    @Test void fullMemberNumberAndNamePermitAuditedAssociationWithoutMovingAnyMoney()throws Exception{
        String pid=profile("","原会员测试",true,"manual-full");card(pid,"CARD-5501","MEMBER-5501");
        d.update("INSERT INTO ku52_consumption_record VALUES(?,?,?,?,?,?,?,?,?,?)","history-full",pid,"source-history-full","yuyao","ORDER-5501","测试消费",35000,"2026-11-20T10:00:00+08:00","RECORDED",now());
        bind("manual-full-code","13900005005","微信测试称呼");String previous=linked();
        var master=d.rows("SELECT * FROM customer_profile ORDER BY id");var cards=d.rows("SELECT * FROM ku52_member_card ORDER BY id");var history=d.rows("SELECT * FROM ku52_consumption_record ORDER BY id");
        var input=query("13900005005","原会员测试","MEMBER-5501");var candidate=rows(preview(pid,input),"candidates").get(0);
        assertTrue(bool(candidate,"canLink"));assertFalse(bool(candidate,"canRememberPhone"));confirm(pid,confirmBody(input,candidate,false),200);
        assertEquals(pid,linked());assertEquals(master,d.rows("SELECT * FROM customer_profile ORDER BY id"));assertEquals(cards,d.rows("SELECT * FROM ku52_member_card ORDER BY id"));assertEquals(history,d.rows("SELECT * FROM ku52_consumption_record ORDER BY id"));
        assertNotEquals(previous,pid);assertEquals("13900005005",wallets.verified(identity).get("phone"));assertTrue(bool(request(get("/api/me/profile"),token,null,200),"memberVerified"));
        // The published mini-program sends no member-link fields. Its existing token
        // and original GET routes must immediately see the manually verified profile.
        var legacyProfile=request(get("/api/me/profile"),token,null,200);
        assertTrue(bool(legacyProfile,"phoneVerified"));assertTrue(bool(legacyProfile,"complete"));assertTrue(bool(legacyProfile,"memberVerified"));
        var legacyWallet=request(get("/api/me/wallets"),token,null,200);
        assertTrue(bool(legacyWallet,"balanceKnown"));assertEquals(123400,integer(legacyWallet,"totalFen",0));assertEquals(1,rows(legacyWallet,"accounts").size());
        var legacyHistory=request(get("/api/me/consumption-records").param("page","1"),token,null,200);
        assertEquals(1,integer(legacyHistory,"total",0));assertEquals("测试消费",rows(legacyHistory,"items").get(0).get("projectName"));
        assertEquals(35000,integer(rows(legacyHistory,"items").get(0),"paidFen",0));
        assertEquals(master,d.rows("SELECT * FROM customer_profile ORDER BY id"));assertEquals(cards,d.rows("SELECT * FROM ku52_member_card ORDER BY id"));assertEquals(history,d.rows("SELECT * FROM ku52_consumption_record ORDER BY id"));
        assertEquals(1,d.count("SELECT COUNT(*) FROM audit_log WHERE action='customer.member-link' AND target_id=?",pid));
    }
    @Test void manuallyLinkedMemberBooksAgainstTheSameProfileInsteadOfTheOldPhoneMatch()throws Exception{
        String pid=profile("13900005120","原会员预约",true,"booking-target");card(pid,"CARD-BOOKING","MEMBER-BOOKING");
        bind("booking-authorize","13900005121","微信测试称呼");String ordinaryProfile=linked();
        var input=query("13900005121","原会员预约","CARD-BOOKING");var candidate=rows(preview(pid,input),"candidates").get(0);
        confirm(pid,confirmBody(input,candidate,false),200);
        var before=d.rows("SELECT * FROM customer_profile ORDER BY id");var cards=d.rows("SELECT * FROM ku52_member_card ORDER BY id");
        var booking=book("13900005121",false);var member=d.object(booking.get("membership"));
        assertTrue(bool(member,"memberVerified"));assertTrue(bool(member,"crossStore"));assertEquals("yuyao",member.get("memberStoreId"));
        assertEquals(pid,d.one("SELECT customer_profile_id FROM appointment_membership WHERE appointment_id=?",booking.get("id")).get("customerProfileId"));
        assertEquals(1,d.count("SELECT COUNT(*) FROM store_customer WHERE store_id='bai-le-men' AND customer_profile_id=?",pid));
        assertEquals(0,d.count("SELECT COUNT(*) FROM store_customer WHERE store_id='bai-le-men' AND customer_profile_id=?",ordinaryProfile));
        assertEquals(before,d.rows("SELECT * FROM customer_profile ORDER BY id"));assertEquals(cards,d.rows("SELECT * FROM ku52_member_card ORDER BY id"));
    }
    @Test void bookingWithAPendingOrConflictingPhoneCannotSelectAMemberOrAddDuplicateProfiles()throws Exception{
        String marked=profile("13900005122!","需核实预约甲",true,"booking-marked");
        String ordinary=profile("13900005122","需核实预约乙",true,"booking-other");
        bind("booking-conflict-authorize","13900005122","微信测试称呼");assertEquals("",linked());
        var before=d.rows("SELECT * FROM customer_profile ORDER BY id");
        for(boolean staff:List.of(false,true)){
            var booking=book("13900005122",staff);assertFalse(bool(d.object(booking.get("membership")),"memberVerified"));
            assertNull(d.one("SELECT customer_profile_id FROM appointment_membership WHERE appointment_id=?",booking.get("id")).get("customerProfileId"));
        }
        assertEquals(0,d.count("SELECT COUNT(*) FROM store_customer WHERE customer_profile_id IN (?,?)",marked,ordinary));
        assertEquals(before,d.rows("SELECT * FROM customer_profile ORDER BY id"));
    }
    @Test void legacyFormattedAuthorizationAndStaffBookingUseTheSameNormalizedMemberProfile()throws Exception{
        String pid=profile("１３９００００５１２３","格式预约测试",true,"booking-formatted");
        bind("booking-formatted-authorize","13900005123","本人称呼");d.update("UPDATE customer_account SET authorized_phone='' WHERE identity_id=?",identity);
        for(boolean staff:List.of(false,true)){
            var booking=book("13900005123",staff);assertTrue(bool(d.object(booking.get("membership")),"memberVerified"));
            assertEquals(pid,d.one("SELECT customer_profile_id FROM appointment_membership WHERE appointment_id=?",booking.get("id")).get("customerProfileId"));
        }
        assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));
        assertEquals("１３９００００５１２３",d.one("SELECT phone FROM customer_profile WHERE id=?",pid).get("phone"));
    }
    @Test void singleMarkedTargetCanRememberVerifiedNumberAndRevokingAliasDoesNotUnlinkAnyone()throws Exception{
        String pid=profile("13900005006!","备用号码测试",true,"alias-target");bind("alias-code-one","13900005006","本人测试");
        var input=query("13900005006","备用号码测试","alias-target");var candidate=rows(preview(pid,input),"candidates").get(0);
        assertTrue(bool(candidate,"canRememberPhone"));confirm(pid,confirmBody(input,candidate,true),200);
        assertEquals(1,d.count("SELECT COUNT(*) FROM customer_verified_phone WHERE customer_profile_id=?",pid));
        login("alias-fixture-two");assertTrue(bool(bind("alias-code-two","13900005006","本人测试"),"memberVerified"));assertEquals(pid,linked());
        request(delete("/api/admin/customers/"+pid+"/member-matching/alias"),hq,Map.of("phone","13900005006"),200);
        assertEquals(pid,linked());login("alias-fixture-three");assertEquals("REVIEW_REQUIRED",bind("alias-code-three","13900005006","本人测试").get("memberLinkStatus"));
    }
    @Test void markedCollisionCanOnlyLinkTheSelectedAccountNotStoreAGlobalAlias()throws Exception{
        String pid=profile("13900005007!","甲测试",true,"shared-target");profile("13900005007","乙测试",true,"shared-other");bind("shared-code","13900005007","待确认本人");
        var input=query("13900005007","甲测试","shared-target");var candidate=rows(preview(pid,input),"candidates").get(0);
        assertTrue(bool(candidate,"conflictingProfiles"));assertTrue(bool(candidate,"canLink"));assertFalse(bool(candidate,"canRememberPhone"));
        confirm(pid,confirmBody(input,candidate,true),409);assertEquals("",linked());
        confirm(pid,confirmBody(input,candidate,false),200);assertEquals(pid,linked());assertEquals(0,d.count("SELECT COUNT(*) FROM customer_verified_phone"));
    }
    @Test void trustedExistingLinkSurvivesLaterConflictingHistoricalEvidence()throws Exception{
        String pid=profile("13900005008","原测试",true,"trusted-existing");bind("existing-first","13900005008","本人测试");profile("13900005008!","新冲突测试",true,"new-conflict");
        var result=bind("existing-next","13900005008","本人测试");assertTrue(bool(result,"memberVerified"));assertEquals(pid,linked());
    }
    @Test void aChangedPreviewOrAnUnverifiedAccountCannotBeConfirmed()throws Exception{
        String pid=profile("13900005009!","过期预检",true,"stale-target");bind("stale-code","13900005009","本人测试");
        var input=query("13900005009","过期预检","stale-target");var candidate=rows(preview(pid,input),"candidates").get(0);
        d.update("UPDATE customer_profile SET shared_note='并发修改' WHERE id=?",pid);confirm(pid,confirmBody(input,candidate,false),409);assertEquals("",linked());
        login("unverified-only");request(put("/api/me/profile"),token,Map.of("name","过期预检","consent",true),200);
        var none=preview(pid,query("13900005010","过期预检","stale-target"));assertTrue(rows(none,"candidates").isEmpty());
        candidate=rows(preview(pid,input),"candidates").get(0);var forged=confirmBody(input,candidate,false);forged.put("identityId",identity);confirm(pid,forged,409);
    }
    @Test void fundedOrMemberOwnedAccountsAreNeverReassignedByManualMatching()throws Exception{
        String pid=profile("","目标测试",true,"protected-target");bind("protected-first","13900005011","本人测试");String previous=linked();
        d.update("INSERT INTO member_wallet(id,customer_profile_id,store_id,external_account,label,balance_fen,version,opening_as_of,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)","protected-wallet",previous,"yuyao","account-protected","旧账户",8800,1,now(),now(),now());
        var input=query("13900005011","目标测试","protected-target");var candidate=rows(preview(pid,input),"candidates").get(0);assertFalse(bool(candidate,"canLink"));
        confirm(pid,confirmBody(input,candidate,false),409);assertEquals(previous,linked());assertEquals(8800,integer(d.one("SELECT balance_fen FROM member_wallet WHERE id='protected-wallet'"),"balanceFen",0));
    }
    @Test void associationClearsOldServiceCodesAndUsesTheActuallyAuthorizedPhone()throws Exception{
        String pid=profile("13900005112","原卡姓名",true,"service-target");bind("service-new-phone","13900005113","本人测试");String previous=linked();
        messages.code(identity);d.update("INSERT INTO member_service_binding VALUES(?,?,?,?,?,?)","member-match-test","service-openid",previous,identity,"13900005113",now());
        var input=query("13900005113","原卡姓名","service-target");var candidate=rows(preview(pid,input),"candidates").get(0);confirm(pid,confirmBody(input,candidate,false),200);
        assertEquals(0,d.count("SELECT COUNT(*) FROM member_service_code WHERE identity_id=?",identity));assertEquals(0,d.count("SELECT COUNT(*) FROM member_service_binding WHERE identity_id=?",identity));
        messages.code(identity);assertEquals("13900005113",d.one("SELECT phone_snapshot FROM member_service_code WHERE identity_id=?",identity).get("phoneSnapshot"));assertEquals("13900005112",d.one("SELECT phone FROM customer_profile WHERE id=?",pid).get("phone"));
    }
    @Test void importNormalizesCosmeticsAndKeepsMarkedRawEvidenceWithoutAutomaticBinding()throws Exception{
        var result=importFile(List.of(List.of("格式测试","+86 139-0000-5014","yuyao","true","金卡","normal-import"),List.of("感叹号测试","13900005015！","yuyao","true","原卡","marked-import")),true,200);
        assertEquals(1,integer(result,"reviewCount",0));assertFalse(((List<?>)result.get("warnings")).isEmpty());
        assertEquals("13900005014",d.one("SELECT phone FROM customer_profile WHERE external_id='normal-import'").get("phone"));
        var record=d.one("SELECT * FROM customer_match_phone WHERE original_phone='13900005015！'");assertTrue(bool(record,"needsReview"));assertEquals("13900005015",record.get("normalizedPhone"));
        bind("marked-import-code","13900005015","本人测试");assertEquals("",linked());
        var listed=rows(request(get("/api/admin/customers?search=13900005015"),hq,null,200),"items");assertTrue(listed.stream().anyMatch(row->"marked-import".equals(str(row,"externalId"))));
    }
    @Test void duplicateNormalizedOrInvalidOrUnkeyedMarkedImportsAreAtomic()throws Exception{
        importFile(List.of(List.of("甲测试","13900005016","yuyao","true","","batch-a"),List.of("乙测试","+8613900005016","yuyao","true","","batch-b")),true,400);
        importFile(List.of(List.of("错误测试","139****5017","yuyao","true","","batch-invalid")),true,400);
        importFile(List.of(List.of("标记测试","13900005018!","yuyao","true","","")),true,400);
        assertEquals(0,d.count("SELECT COUNT(*) FROM customer_profile"));
    }
    @Test void completeSourceCardAndMemberIdentifiersAreSearchable()throws Exception{
        String pid=profile("","检索测试",true,"source-search");card(pid,"CARD-EXACT-123","MEMBER-EXACT-123");
        for(String search:List.of("source-search","CARD-EXACT-123","MEMBER-EXACT-123")){
            var page=request(get("/api/admin/customers").param("search",search),hq,null,200);assertEquals(pid,rows(page,"items").get(0).get("id"));
        }
        request(get("/api/admin/customers").param("search","MEMBER-EXACT-123"),manager,null,200);
    }
    @Test void onlyHeadquartersWithMasterWriteAndPhonePermissionsCanPreviewOrConfirm()throws Exception{
        String pid=profile("13900005019!","权限测试",true,"permission-test");var input=query("13900005019","权限测试","permission-test");
        request(post("/api/admin/customers/"+pid+"/member-matching/preview"),manager,input,403);
        for(String permission:List.of("customers:master","customers:write","appointments:phone")){
            d.update("DELETE FROM role_permission WHERE role_id='hq' AND permission_code=?",permission);
            try{request(post("/api/admin/customers/"+pid+"/member-matching/preview"),hq,input,403);}
            finally{d.update("INSERT INTO role_permission VALUES('hq',?)",permission);}
        }
    }

    @Test void authorizingBeforeImportUpgradesTheSameProfileWithoutAnotherLogin()throws Exception{
        bind("before-import-code","13900005201","微信称呼");String original=linked();String originalToken=token;
        var before=d.one("SELECT * FROM customer_account WHERE identity_id=?",identity);
        var result=importFile(List.of(List.of("导入会员姓名","+86 139-0000-5201","yuyao","true","金卡","later-member-201")),true,200);
        assertEquals(1,integer(result,"imported",0));assertEquals(original,linked());assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));
        card(original,"CARD-LATER-201","MEMBER-LATER-201");
        var current=request(get("/api/me/profile"),originalToken,null,200);
        assertTrue(bool(current,"memberVerified"));assertTrue(bool(current,"complete"));assertEquals("微信称呼",current.get("name"));
        assertEquals(before.get("phoneVerifiedAt"),d.one("SELECT * FROM customer_account WHERE identity_id=?",identity).get("phoneVerifiedAt"));
        assertEquals(123400,integer(request(get("/api/me/wallets"),originalToken,null,200),"totalFen",0));
        assertEquals("导入会员姓名",d.one("SELECT name FROM customer_profile WHERE id=?",original).get("name"));
    }

    @Test void importingCorrectedMemberResolvesAnAlreadyAuthorizedPendingAccount()throws Exception{
        String target=profile("13900005202!","待核实会员",true,"later-member-202");
        bind("pending-before-import","13900005202","本人称呼");assertEquals("",linked());
        // The legacy contact has now been checked by staff, before a later normal import.
        d.update("UPDATE customer_profile SET phone='13900005202' WHERE id=?",target);
        importFile(List.of(List.of("待核实会员","13900005202","yuyao","true","金卡","later-member-202")),true,200);
        assertEquals(target,linked(),"A successful import must also reconcile existing authorized accounts");
        assertTrue(bool(request(get("/api/me/profile"),token,null,200),"memberVerified"));
    }

    @Test void existingTokenCanFindALaterLegacyMemberDirectlyFromWalletAndHistory()throws Exception{
        bind("legacy-later-code","13900005203","微信称呼");String placeholder=linked();
        var preserved=d.one("SELECT * FROM customer_profile WHERE id=?",placeholder);
        String target=profile("+86 139-0000-5203","后导入会员",true,"later-member-203");card(target,"CARD-LATER-203","MEMBER-LATER-203");
        d.update("INSERT INTO ku52_consumption_record VALUES(?,?,?,?,?,?,?,?,?,?)","later-history",target,"source-later-history","yuyao","ORDER-LATER","后导入消费",45000,"2026-11-20T10:00:00+08:00","RECORDED",now());
        var cards=d.rows("SELECT * FROM ku52_member_card");var history=d.rows("SELECT * FROM ku52_consumption_record");
        assertEquals(123400,integer(request(get("/api/me/wallets"),token,null,200),"totalFen",0));
        assertEquals(target,linked());assertEquals(1,integer(request(get("/api/me/consumption-records"),token,null,200),"total",0));
        assertEquals(preserved,d.one("SELECT * FROM customer_profile WHERE id=?",placeholder));
        assertEquals(cards,d.rows("SELECT * FROM ku52_member_card"));assertEquals(history,d.rows("SELECT * FROM ku52_consumption_record"));
        assertEquals(1,d.count("SELECT COUNT(*) FROM audit_log WHERE action='customer.member-auto-link' AND target_id=?",target));
        request(get("/api/me/profile"),token,null,200);request(get("/api/me/wallets"),token,null,200);
        assertEquals(1,d.count("SELECT COUNT(*) FROM audit_log WHERE action='customer.member-auto-link' AND target_id=?",target));
    }

    @Test void markedLaterImportNeedsReviewInsteadOfReturningThePlaceholderBalance()throws Exception{
        bind("marked-later-code","13900005204","微信称呼");String placeholder=linked();
        importFile(List.of(List.of("异常号会员","13900005204!","yuyao","true","金卡","later-member-204")),true,200);
        String target=str(d.one("SELECT id FROM customer_profile WHERE external_id='later-member-204'"),"id");card(target,"CARD-LATER-204","MEMBER-LATER-204");
        var current=request(get("/api/me/profile"),token,null,200);
        assertEquals("REVIEW_REQUIRED",current.get("memberLinkStatus"));assertFalse(bool(current,"memberVerified"));
        assertEquals(placeholder,linked());assertNotEquals(target,linked());
        request(get("/api/me/wallets"),token,null,409);request(get("/api/me/consumption-records"),token,null,409);
        assertEquals(123400,integer(d.one("SELECT balance_fen FROM ku52_member_card WHERE customer_profile_id=?",target),"balanceFen",0));
    }

    @Test void laterConflictingMembersNeverChooseTheFirstMatch()throws Exception{
        bind("many-later-code","13900005205","微信称呼");String placeholder=linked();
        profile("+86 139-0000-5205","甲会员",true,"later-member-205a");profile("１３９００００５２０５","乙会员",true,"later-member-205b");
        assertEquals("REVIEW_REQUIRED",request(get("/api/me/profile"),token,null,200).get("memberLinkStatus"));
        assertEquals(placeholder,linked());request(get("/api/me/wallets"),token,null,409);
    }

    @Test void bookingAlsoReconcilesALaterMemberWithoutRequiringTheProfilePage()throws Exception{
        bind("booking-later-code","13900005206","微信称呼");String placeholder=linked();
        String target=profile("+86 139-0000-5206","后导入会员",true,"later-member-206");
        var appointment=book("13900005206",false);
        assertEquals(target,linked());assertTrue(bool(d.object(appointment.get("membership")),"memberVerified"));
        assertEquals(target,d.one("SELECT customer_profile_id FROM appointment_membership WHERE appointment_id=?",appointment.get("id")).get("customerProfileId"));
        assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile WHERE id=?",placeholder));
    }

    @Test void legacyImplicitAuthorizationCanReconcileWithoutModifyingTheAuthorizedTime()throws Exception{
        bind("implicit-later-code","13900005207","微信称呼");String old=linked();
        String target=profile("１３９００００５２０７","后导入会员",true,"later-member-207");
        d.update("UPDATE customer_account SET authorized_phone='',membership_link_rule='' WHERE identity_id=?",identity);
        Object verifiedAt=d.one("SELECT phone_verified_at FROM customer_account WHERE identity_id=?",identity).get("phoneVerifiedAt");
        assertTrue(bool(request(get("/api/me/profile"),token,null,200),"memberVerified"));assertEquals(target,linked());assertNotEquals(old,target);
        assertEquals(verifiedAt,d.one("SELECT phone_verified_at FROM customer_account WHERE identity_id=?",identity).get("phoneVerifiedAt"));
    }

    @Test void aFundedPlaceholderIsNotReassignedAndManualAssociationsStayAuthoritative()throws Exception{
        bind("funded-later-code","13900005208","微信称呼");String old=linked();
        card(old,"CARD-OLD-208","MEMBER-OLD-208");String target=profile("+86 139-0000-5208","后导入会员",true,"later-member-208");
        var cards=d.rows("SELECT * FROM ku52_member_card");
        request(get("/api/me/wallets"),token,null,200);assertEquals(old,linked());assertEquals(cards,d.rows("SELECT * FROM ku52_member_card"));
        d.update("DELETE FROM ku52_member_card WHERE customer_profile_id=?",old);
        d.update("UPDATE customer_account SET membership_link_rule='ADMIN_VERIFIED' WHERE identity_id=?",identity);
        request(get("/api/me/profile"),token,null,200);assertEquals(old,linked());assertNotEquals(target,linked());
    }

    @Test void revokedPhoneAuthorizationIsNeverRecreatedByAnImport()throws Exception{
        bind("revoked-later-code","13900005209","微信称呼");String old=linked();
        d.update("UPDATE customer_account SET phone_verified_at=NULL WHERE identity_id=?",identity);
        importFile(List.of(List.of("导入会员","13900005209","yuyao","true","金卡","later-member-209")),true,200);
        var current=request(get("/api/me/profile"),token,null,200);
        assertFalse(bool(current,"phoneVerified"));assertFalse(bool(current,"memberVerified"));assertEquals("PHONE_REQUIRED",current.get("memberLinkStatus"));assertEquals(old,linked());
        request(get("/api/me/wallets"),token,null,409);
    }

    @Test void previewsAndRejectedBatchesDoNotReassociateAccounts()throws Exception{
        String target=profile("13900005210!","原会员",true,"later-member-210");
        bind("preview-later-code","13900005210","微信称呼");assertEquals("",linked());
        d.update("UPDATE customer_profile SET phone='13900005210' WHERE id=?",target);
        var row=List.of("原会员","13900005210","yuyao","true","金卡","later-member-210");
        importFile(List.of(row),false,200);assertEquals("",linked());
        importFile(List.of(row,List.of("重复号码","+8613900005210","yuyao","true","金卡","other-210")),true,400);assertEquals("",linked());
        assertEquals(0,d.count("SELECT COUNT(*) FROM audit_log WHERE action='customer.member-auto-link' AND target_id=?",target));
        importFile(List.of(row),true,200);assertEquals(target,linked());
    }

    @Test void wholeBatchConflictsAreReviewedBeforeAnInPlaceMembershipUpgradeIsExposed()throws Exception{
        bind("batch-later-code","13900005211","微信称呼");String old=linked();
        importFile(List.of(List.of("正常号会员","13900005211","yuyao","true","金卡","later-member-211a"),
            List.of("异常号会员","13900005211!","yuyao","true","金卡","later-member-211b")),true,200);
        var current=request(get("/api/me/profile"),token,null,200);
        assertEquals(old,linked());assertEquals("REVIEW_REQUIRED",current.get("memberLinkStatus"));assertFalse(bool(current,"memberVerified"));
        request(get("/api/me/wallets"),token,null,409);
    }

    @Test void automaticReassociationRevokesOldServiceCodesButPreservesBothMasters()throws Exception{
        bind("service-later-code","13900005212","微信称呼");String old=linked();
        messages.code(identity);d.update("INSERT INTO member_service_binding VALUES(?,?,?,?,?,?)","member-match-test","later-service-openid",old,identity,"13900005212",now());
        String target=profile("+86 139-0000-5212","后导入会员",true,"later-member-212");
        var masters=d.rows("SELECT * FROM customer_profile ORDER BY id");
        request(get("/api/me/profile"),token,null,200);assertEquals(target,linked());
        assertEquals(0,d.count("SELECT COUNT(*) FROM member_service_code WHERE identity_id=?",identity));
        assertEquals(0,d.count("SELECT COUNT(*) FROM member_service_binding WHERE identity_id=?",identity));
        assertEquals(masters,d.rows("SELECT * FROM customer_profile ORDER BY id"));
    }
}
