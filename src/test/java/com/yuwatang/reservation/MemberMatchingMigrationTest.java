package com.yuwatang.reservation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.UUID;
import static com.yuwatang.reservation.Data.*;
import static org.junit.jupiter.api.Assertions.*;

class MemberMatchingMigrationTest {
    @Test void upgradingOnlyAddsMatchingInfrastructureAndDoesNotReimportOrRewriteExistingCustomers(){
        var source=new DriverManagerDataSource("jdbc:h2:mem:member_upgrade_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        Flyway.configure().dataSource(source).locations("classpath:db/migration").target("20").load().migrate();
        var d=new Data(new JdbcTemplate(source),new ObjectMapper());
        d.update("INSERT INTO customer_profile VALUES(?,?,?,?,?,?,?,?,?)","existing-member","13900005999!","既有档案",true,"原等级",null,"保留既有备注","ORIGINAL-999",now());
        var before=d.one("SELECT * FROM customer_profile WHERE id='existing-member'");
        Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
        assertEquals(before,d.one("SELECT * FROM customer_profile WHERE id='existing-member'"));
        assertEquals(1,d.count("SELECT COUNT(*) FROM customer_profile"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM customer_match_phone"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM customer_verified_phone"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM member_wallet"));
        assertEquals(0,d.count("SELECT COUNT(*) FROM ku52_member_card"));
        assertEquals(1,d.count("SELECT COUNT(*) FROM customer_matching_guard"));
    }
}
