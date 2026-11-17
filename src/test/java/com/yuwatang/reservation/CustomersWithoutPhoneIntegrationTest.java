package com.yuwatang.reservation;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_no_phone;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-no-phone","app.jwt-secret=no-phone-tests-only-at-least-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-app-id=","app.wechat.service-secret=",
    "app.ku52-sync.enabled=false"
})
@AutoConfigureMockMvc
class CustomersWithoutPhoneIntegrationTest {
    @Autowired Data d;@Autowired MockMvc mvc;@Autowired AuthService auth;
    String hq,branch;
    @BeforeEach void setup(){
        for(String table:List.of("member_wallet_entry","member_wallet","store_customer","customer_profile","customer_identity"))d.update("DELETE FROM "+table);
        hq=admin("hq");branch=admin("yuyao-manager");
    }
    String admin(String uid){return auth.token(uid,"ADMIN",integer(d.one("SELECT token_version FROM app_user WHERE id=?",uid),"tokenVersion",0));}
    Map<String,Object> json(MockHttpServletRequestBuilder request,String bearer,Object input,int expected)throws Exception{
        if(bearer!=null)request.header("Authorization","Bearer "+bearer);
        if(input!=null)request.contentType("application/json").content(d.stringify(input));
        var response=mvc.perform(request).andReturn().getResponse();String body=response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected,response.getStatus(),body);return d.object(body);
    }
    Map<String,Object> input(String name){return new LinkedHashMap<>(Map.of("name",name,"phone","","phoneStatus","NO_PHONE","contactNote","客户确认无手机号，凭会员卡核实","storeId","yuyao","memberVerified",true,"memberGrade","折扣卡","sharedNote","","requestKey",id()));}
    String create(String name)throws Exception{return str(json(post("/api/admin/customers"),hq,input(name),200),"id");}
    @SuppressWarnings("unchecked") List<Map<String,Object>> rows(Map<String,Object> page){return (List<Map<String,Object>>)page.get("items");}
    Map<String,Object> edit(String phone,String state){return new LinkedHashMap<>(Map.of("storeId","yuyao","name","原会员","phone",phone,"phoneStatus",state,"contactNote","客户核实","memberVerified",true,"memberGrade","折扣卡","sharedNote","","privateNote",""));}
    MockMultipartFile file(List<String> headers,List<List<String>> rows)throws Exception{
        try(var book=new XSSFWorkbook();var bytes=new ByteArrayOutputStream()){
            var sheet=book.createSheet("资料");var top=sheet.createRow(0);for(int i=0;i<headers.size();i++)top.createCell(i).setCellValue(headers.get(i));
            int n=1;for(var values:rows){var row=sheet.createRow(n++);for(int i=0;i<values.size();i++)row.createCell(i).setCellValue(values.get(i));}
            book.write(bytes);return new MockMultipartFile("file","fixture.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",bytes.toByteArray());
        }
    }
    @Test void twoCustomersWithoutPhonesStaySeparateAndCreateRetriesAreIdempotent()throws Exception{
        var request=input("Alex");var one=json(post("/api/admin/customers"),hq,request,200);var retry=json(post("/api/admin/customers"),hq,request,200);
        assertEquals(one.get("id"),retry.get("id"));assertTrue(bool(retry,"replayed"));String other=create("Alex");assertNotEquals(other,one.get("id"));
        assertEquals(2,d.count("SELECT COUNT(*) FROM customer_profile WHERE phone IS NULL"));
        var page=json(get("/api/admin/customers?phoneStatus=NO_PHONE"),hq,null,200);assertEquals(2,integer(page,"total",0));
        assertTrue(rows(page).stream().allMatch(r->str(r,"phone").isEmpty()&&str(r,"phoneStatus").equals("NO_PHONE")&&bool(r,"memberVerified")));
        assertTrue(rows(page).stream().allMatch(r->str(r,"originalStoreId").isEmpty()),"Creation store is not proof of first recharge ownership");
        request.put("name","Different input");json(post("/api/admin/customers"),hq,request,409);
    }
    @Test void noPhoneImportUsesExternalIdentityAcrossRetriesAndSupportsLegacySixColumns()throws Exception{
        var headers=new ArrayList<>(FilesApi.HEADERS.get("members"));headers.addAll(List.of("phoneStatus","contactNote"));
        var data=List.of(List.of("Alex","","yuyao","true","","ku52:4506:fixture-a","NO_PHONE","客户确认无手机号"),List.of("Alex","","yuyao","true","","ku52:4506:fixture-b","NO_PHONE","客户确认无手机号"));
        var sheet=file(headers,data);json(multipart("/api/admin/imports/members?commit=true").file(sheet),hq,null,200);
        var before=d.rows("SELECT * FROM customer_profile ORDER BY id");json(multipart("/api/admin/imports/members?commit=true").file(sheet),hq,null,200);
        assertEquals(before,d.rows("SELECT * FROM customer_profile ORDER BY id"));assertEquals(2,d.count("SELECT COUNT(*) FROM customer_contact WHERE phone_status='NO_PHONE'"));
        var legacy=file(FilesApi.HEADERS.get("members"),List.of(List.of("旧模板无电话","","yuyao","true","","ku52:4506:fixture-c")));
        json(multipart("/api/admin/imports/members?commit=true").file(legacy),hq,null,200);
        assertEquals(1,integer(json(get("/api/admin/customers?phoneStatus=UNKNOWN"),hq,null,200),"total",0));
    }
    @Test void missingIdentityDuplicateIdentityAndPhoneSourceConflictsNeverWritePartialRows()throws Exception{
        var headers=FilesApi.HEADERS.get("members");
        for(var data:List.of(List.of(List.of("无编号","","yuyao","true","","")),List.of(List.of("一","","yuyao","true","","same"),List.of("二","","yuyao","true","","same")))){
            json(multipart("/api/admin/imports/members?commit=true").file(file(headers,data)),hq,null,400);assertEquals(0,d.count("SELECT COUNT(*) FROM customer_profile"));
        }
        var first=input("有号码客户");first.put("phone","13900007111");first.put("phoneStatus","PROVIDED");json(post("/api/admin/customers"),hq,first,200);
        var conflict=file(headers,List.of(List.of("同号不同档案","13900007111","yuyao","true","","ku52:different")));
        var preview=json(multipart("/api/admin/imports/members").file(conflict),hq,null,200);assertFalse(bool(preview,"valid"));
        json(multipart("/api/admin/imports/members?commit=true").file(conflict),hq,null,400);assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));
    }
    @Test void addingInternationalPhoneKeepsTheExactWalletAndCustomerIdentity()throws Exception{
        String pid=create("原会员");var opening=new LinkedHashMap<String,Object>();
        opening.putAll(Map.of("storeId","yuyao","externalAccount","CARD-NO-PHONE-01","label","原卡","amount","3928.01","asOf",OffsetDateTime.now(ZONE).minusMinutes(1).toString(),"referenceNo","source-proof","note","核对后的期初余额","requestKey",id()));
        json(post("/api/admin/customers/"+pid+"/wallets"),hq,opening,200);
        var wallets=d.rows("SELECT * FROM member_wallet WHERE customer_profile_id=?",pid);var ledger=d.rows("SELECT * FROM member_wallet_entry");
        json(put("/api/admin/customers/"+pid),hq,Map.of("phone","+447700900123","phoneStatus","PROVIDED","contactNote","客户补录国际号码"),200);
        assertEquals(wallets,d.rows("SELECT * FROM member_wallet WHERE customer_profile_id=?",pid));assertEquals(ledger,d.rows("SELECT * FROM member_wallet_entry"));
        assertEquals(392801L,((Number)wallets.get(0).get("balanceFen")).longValue());
        var profile=d.one("SELECT member_verified,member_grade,name FROM customer_profile WHERE id=?",pid);
        assertTrue(bool(profile,"memberVerified"));assertEquals("折扣卡",profile.get("memberGrade"));assertEquals("原会员",profile.get("name"));
        var row=rows(json(get("/api/admin/customers?search="+pid),hq,null,200)).get(0);assertEquals(pid,row.get("customerNumber"));assertEquals("+44****0123",row.get("phone"));assertFalse(bool(row,"phoneVerified"));
        assertEquals(1,integer(json(get("/api/admin/customers?search=CARD-NO-PHONE-01"),hq,null,200),"total",0));
        assertEquals("+447700900123",json(get("/api/admin/customers/"+pid+"/phone"),hq,null,200).get("phone"));
    }
    @Test void confirmedNoPhoneRevokesOldSelfServiceAuthorizationWithoutDeletingTheCustomer()throws Exception{
        var input=input("原会员");input.put("phone","13900007112");input.put("phoneStatus","PROVIDED");String pid=str(json(post("/api/admin/customers"),hq,input,200),"id");
        var session=auth.customerSession("no-phone-identity",false);String identity=str(d.one("SELECT id FROM customer_identity WHERE openid='no-phone-identity'"),"id");
        d.update("UPDATE customer_account SET customer_profile_id=?,phone_verified_at=? WHERE identity_id=?",pid,now(),identity);
        json(put("/api/admin/customers/"+pid),hq,edit("","NO_PHONE"),200);
        assertNull(d.one("SELECT phone FROM customer_profile WHERE id=?",pid).get("phone"));
        assertNull(d.one("SELECT phone_verified_at FROM customer_account WHERE identity_id=?",identity).get("phoneVerifiedAt"));
        assertEquals(pid,d.one("SELECT customer_profile_id FROM customer_account WHERE identity_id=?",identity).get("customerProfileId"));
        json(get("/api/me/wallets"),str(session,"token"),null,409);
    }
    @Test void staffScopeAndExistingPhoneUniquenessRemainEnforced()throws Exception{
        json(post("/api/admin/customers"),branch,input("越权"),403);String pid=create("原会员");
        json(put("/api/admin/customers/"+pid),branch,edit("","NO_PHONE"),403);
        json(put("/api/admin/customers/"+pid),branch,Map.of("storeId","yuyao","privateNote","本店接待"),200);
        var numbered=input("另一位");numbered.put("phone","13900007113");numbered.put("phoneStatus","PROVIDED");json(post("/api/admin/customers"),hq,numbered,200);
        json(put("/api/admin/customers/"+pid),hq,edit("13900007113","PROVIDED"),409);
        json(put("/api/admin/customers/"+pid),hq,edit("10080003693","PROVIDED"),400);
        json(get("/api/admin/customers?phoneStatus=INVALID"),hq,null,400);
    }
}
