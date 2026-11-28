package com.yuwatang.reservation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ServiceAutoRepliesMigrationTest {
    @Test void upgradePreservesExistingSettingsAndDoesNotGrantCustomOrBranchRoles(){
        var source=new DriverManagerDataSource("jdbc:h2:mem:auto_reply_upgrade_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        Flyway.configure().dataSource(source).locations("classpath:db/migration").target("19").load().migrate();
        var d=new Data(new JdbcTemplate(source),new ObjectMapper());
        d.update("INSERT INTO app_role VALUES('hq','总部管理员','GLOBAL',TRUE)");
        d.update("INSERT INTO app_role VALUES('custom-global','自定义总部岗位','GLOBAL',FALSE)");
        d.update("INSERT INTO app_role VALUES('manager','门店店长','STORE',TRUE)");
        for(String role:new String[]{"hq","custom-global","manager"})for(String permission:new String[]{"wechat-menu:read","wechat-menu:write"})d.update("INSERT INTO role_permission VALUES(?,?)",role,permission);
        d.update("INSERT INTO app_setting VALUES('keep-config','旧配置保留')");
        d.update("UPDATE wechat_service_menu SET revision=5,draft_json='{\"button\":[]}',published_at='old-published' WHERE id='default'");
        d.update("INSERT INTO member_service_receipt VALUES('old-receipt','old-reply',9999999999)");
        Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
        assertEquals(2,d.count("SELECT COUNT(*) FROM role_permission WHERE role_id='hq' AND permission_code LIKE 'service-replies:%'"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM role_permission WHERE role_id<>'hq' AND permission_code LIKE 'service-replies:%'"));
        assertEquals("旧配置保留",d.one("SELECT setting_value FROM app_setting WHERE setting_key='keep-config'").get("settingValue"));
        assertEquals(5,Data.integer(d.one("SELECT revision FROM wechat_service_menu"),"revision",-1));
        assertEquals("old-reply",d.one("SELECT reply_text FROM member_service_receipt").get("replyText"));
        var config=d.object(d.one("SELECT config_json FROM wechat_service_reply_config").get("configJson"));
        assertTrue(Data.bool(config,"enabled"));assertFalse(Data.bool(d.object(config.get("fallback")),"enabled"));assertEquals(0,d.count("SELECT COUNT(*) FROM wechat_service_reply_event"));
    }
    @Test void revokedBuiltinReadPermissionIsNotSilentlyRestored(){
        var source=new DriverManagerDataSource("jdbc:h2:mem:auto_reply_revoke_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        Flyway.configure().dataSource(source).locations("classpath:db/migration").target("19").load().migrate();
        var d=new Data(new JdbcTemplate(source),new ObjectMapper());d.update("INSERT INTO app_role VALUES('hq','总部管理员','GLOBAL',TRUE)");d.update("INSERT INTO role_permission VALUES('hq','wechat-menu:write')");
        Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();assertEquals(0,d.count("SELECT COUNT(*) FROM role_permission WHERE permission_code LIKE 'service-replies:%'"));
    }
}
