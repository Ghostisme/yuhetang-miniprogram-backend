package com.yuwatang.reservation;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import static com.yuwatang.reservation.Data.*;

/** Select the accounting authority explicitly; never merge two live ledgers. */
@Service
class MemberDataSource {
    final String source;
    MemberDataSource(@Value("${app.member-data.source:AUTO}") String source,@Value("${app.mode:local}") String mode){
        String selected=source.strip().toUpperCase(Locale.ROOT);
        if(selected.equals("AUTO"))selected=mode.equalsIgnoreCase("production")?"KU52":"LOCAL";
        if(!Set.of("KU52","LOCAL").contains(selected))throw new IllegalArgumentException("MEMBER_DATA_SOURCE must be KU52 or LOCAL");
        this.source=selected;
    }
    boolean ku52(){return source.equals("KU52");}
    void requireLocal(){if(ku52())throw error(409,"当前会员记账来源为酷鼠，本地期初、充值、扣款及历史补录尚未启用。请在酷鼠完成操作后更新查询。");}
    Map<String,Object> info(){return Map.of("dataSource",source,"localMaintenanceEnabled",!ku52());}
}
