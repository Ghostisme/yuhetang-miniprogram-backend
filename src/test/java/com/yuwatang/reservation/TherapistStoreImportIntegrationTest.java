package com.yuwatang.reservation;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:yht_therapist_store_import;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa","spring.datasource.password=","app.mode=local",
    "app.data-dir=target/isolated-therapist-store-import","app.jwt-secret=therapist-import-isolated-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-app-id=","app.wechat.service-secret=",
    "app.sms.secret-id=","app.sms.secret-key="
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TherapistStoreImportIntegrationTest {
    @Autowired MockMvc mvc; @Autowired Data d; @Autowired AuthService auth;
    @Autowired FilesApi files; @Autowired CatalogService catalog;
    @Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    String token;
    @BeforeAll void setup(){
        scheduler.destroy();
        token=auth.token("hq","ADMIN",integer(d.one("SELECT token_version FROM app_user WHERE id='hq'"),"tokenVersion",0));
        for(String store:List.of("yuyao","bai-le-men")){
            var profile=d.object(d.one("SELECT profile_json FROM store WHERE id=?",store).get("profileJson"));
            profile.put("catalogMode","INDEPENDENT");
            d.update("UPDATE store SET profile_json=? WHERE id=?",d.stringify(profile),store);
            d.update("INSERT INTO store_service VALUES(?,?,?,?,?,?)",store,"local-"+store,true,d.stringify(Map.of("name","本店推拿","enabled",true)),1,now());
        }
        d.update("INSERT INTO store_service VALUES(?,?,?,?,?,?)","yuyao","local-yuyao-unpublished",true,d.stringify(Map.of("name","尚未开放的本店项目","enabled",false)),1,now());
        catalog.invalidateSite();
    }
    Map<String,Object> call(String id,String services,boolean commit)throws Exception{
        var row=List.<Object>of(id,"测试调理师","yuyao","高级","中医推拿",services,"true","true","false");
        byte[] bytes=files.workbook("teachers.xlsx",FilesApi.HEADERS.get("therapists"),List.of(row)).getBody();
        var response=mvc.perform(multipart("/api/admin/imports/therapists")
            .file(new MockMultipartFile("file","teachers.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",bytes))
            .param("commit",String.valueOf(commit)).header("Authorization","Bearer "+token)).andReturn().getResponse();
        assertEquals(200,response.getStatus(),response.getContentAsString(StandardCharsets.UTF_8));
        return d.object(response.getContentAsString(StandardCharsets.UTF_8));
    }
    @Test void independentStoreServiceCanBeImportedAndShownToClients()throws Exception{
        int before=d.count("SELECT COUNT(*) FROM therapist");
        assertEquals(true,call("import-local-teacher","local-yuyao",false).get("valid"));
        assertEquals(before,d.count("SELECT COUNT(*) FROM therapist"));
        assertEquals(1,integer(call("import-local-teacher","local-yuyao",true),"imported",0));
        var teacher=catalog.therapists("yuyao",true).stream().filter(t->"import-local-teacher".equals(str(t,"id"))).findFirst().orElseThrow();
        assertEquals(List.of("local-yuyao"),d.strings(teacher.get("serviceIds")));
    }
    @Test void foreignBrandMissingEmptyAndRepeatedServicesFailWithoutWriting()throws Exception{
        int before=d.count("SELECT COUNT(*) FROM therapist");
        for(String services:List.of("local-bai-le-men","massage","local-yuyao,","local-yuyao,local-yuyao","missing"))
            assertEquals(false,call("invalid-import-teacher",services,false).get("valid"),services);
        assertEquals(before,d.count("SELECT COUNT(*) FROM therapist"));
    }
    @Test void unpublishedStoreServiceCanBeRecordedWithoutOpeningBookings()throws Exception{
        assertEquals(true,call("import-unpublished-service-teacher","local-yuyao-unpublished",false).get("valid"));
        assertEquals(1,integer(call("import-unpublished-service-teacher","local-yuyao-unpublished",true),"imported",0));
        assertTrue(catalog.storeServices("yuyao",false).stream().anyMatch(s->"local-yuyao-unpublished".equals(str(s,"id"))));
        assertFalse(catalog.storeServices("yuyao",true).stream().anyMatch(s->"local-yuyao-unpublished".equals(str(s,"id"))));
        var teacher=d.one("SELECT profile_json FROM therapist WHERE id=?","import-unpublished-service-teacher");
        assertEquals(List.of("local-yuyao-unpublished"),d.strings(d.object(teacher.get("profileJson")).get("serviceIds")));
    }
}
