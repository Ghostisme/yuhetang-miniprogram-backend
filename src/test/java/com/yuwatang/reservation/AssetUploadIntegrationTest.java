package com.yuwatang.reservation;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import javax.imageio.ImageIO;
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
    "spring.datasource.url=jdbc:h2:mem:yht_asset_upload_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa","spring.datasource.password=",
    "app.mode=local","app.data-dir=target/isolated-asset-upload-test-data",
    "app.jwt-secret=asset-upload-tests-only-secret-more-than-32-characters",
    "app.admin-password=Yht@9800dev","app.pms.enabled=false",
    "app.wechat.app-id=","app.wechat.secret=","app.wechat.service-app-id=","app.wechat.service-secret=",
    "app.sms.secret-id=","app.sms.secret-key="
})
@AutoConfigureMockMvc @TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AssetUploadIntegrationTest {
    @Autowired MockMvc mvc;@Autowired Data d;@Autowired AuthService auth;@Autowired org.springframework.core.env.Environment environment;
    @Autowired ScheduledAnnotationBeanPostProcessor scheduler;
    @BeforeAll void noJobs(){scheduler.destroy();}
    @BeforeEach void reset(){d.update("DELETE FROM asset");}
    @AfterEach void cleanFiles()throws Exception{
        Path root=Path.of(environment.getRequiredProperty("app.data-dir"),"uploads").toAbsolutePath().normalize();
        for(var row:d.rows("SELECT url FROM asset")){
            Path target=root.resolve(str(row,"url").substring("/uploads/".length())).normalize();
            assertTrue(target.startsWith(root));Files.deleteIfExists(target);
        }
    }
    byte[] png()throws Exception{var out=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(8,8,BufferedImage.TYPE_INT_RGB),"png",out);return out.toByteArray();}
    Map<String,Object> upload(String who,String store,String name,byte[] bytes,int status)throws Exception{
        var request=multipart("/api/admin/assets").file(new MockMultipartFile("file",name,"image/png",bytes)).param("storeId",store);
        if(who!=null)request.header("Authorization","Bearer "+auth.token(who,"ADMIN",0));
        var result=mvc.perform(request).andReturn().getResponse();String body=result.getContentAsString(StandardCharsets.UTF_8);assertEquals(status,result.getStatus(),body);return d.object(body);
    }
    String list(String who)throws Exception{
        var result=mvc.perform(get("/api/admin/assets").header("Authorization","Bearer "+auth.token(who,"ADMIN",0))).andReturn().getResponse();assertEquals(200,result.getStatus());return result.getContentAsString(StandardCharsets.UTF_8);
    }
    @Test void uploadImmediatelyRegistersReadableAssetWithoutPublishingOrChangingBusinessRecords()throws Exception{
        var before=d.one("SELECT draft_json,published_json FROM site_config WHERE id='brand'");
        var result=upload("hq","","首页封面.png",png(),200);
        assertTrue(str(result,"url").matches("/uploads/[a-zA-Z0-9-]+\\.png"));
        var stored=d.one("SELECT * FROM asset WHERE id=?",result.get("id"));assertNull(stored.get("storeId"));assertEquals("首页封面.png",stored.get("title"));
        assertArrayEquals(png(),Files.readAllBytes(Path.of(environment.getRequiredProperty("app.data-dir"),str(result,"url").substring(1))));
        assertTrue(list("hq").contains(str(result,"url")));assertTrue(list("yuyao-manager").contains(str(result,"url")));
        assertEquals(before,d.one("SELECT draft_json,published_json FROM site_config WHERE id='brand'"));
    }
    @Test void branchUploadsAreScopedAndInvisibleToOtherBranches()throws Exception{
        var result=upload("yuyao-manager","","本店相册.png",png(),200);
        assertEquals("yuyao",d.one("SELECT * FROM asset WHERE id=?",result.get("id")).get("storeId"));
        assertTrue(list("yuyao-manager").contains(str(result,"url")));assertFalse(list("bai-manager").contains(str(result,"url")));assertTrue(list("hq").contains(str(result,"url")));
        upload("yuyao-manager","bai-le-men","其他门店.png",png(),404);assertEquals(1,d.count("SELECT COUNT(*) FROM asset"));
    }
    @Test void headOfficeCanUploadForChosenStoreAndSameFilenameDoesNotOverwrite()throws Exception{
        var first=upload("hq","yuyao","同名.png",png(),200);var second=upload("hq","yuyao","同名.png",png(),200);
        assertNotEquals(first.get("url"),second.get("url"));assertEquals(2,d.count("SELECT COUNT(*) FROM asset WHERE store_id='yuyao'"));
        assertTrue(list("yuyao-manager").contains(str(first,"url")));assertFalse(list("bai-manager").contains(str(first,"url")));
    }
    @Test void rejectsUnauthenticatedForbiddenAndInvalidFilesWithoutRegisteringAssets()throws Exception{
        upload(null,"","照片.png",png(),401);
        d.update("DELETE FROM role_permission WHERE role_id='manager' AND permission_code='assets:write'");
        try{upload("yuyao-manager","yuyao","照片.png",png(),403);}finally{d.update("INSERT INTO role_permission VALUES('manager','assets:write')");}
        upload("hq","","空图.png",new byte[0],400);upload("hq","","过大.png",new byte[5*1024*1024+1],400);
        upload("hq","","伪装.png","not-an-image".getBytes(StandardCharsets.UTF_8),400);
        assertEquals(0,d.count("SELECT COUNT(*) FROM asset"));
    }
}
