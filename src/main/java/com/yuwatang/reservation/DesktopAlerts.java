package com.yuwatang.reservation;

import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import static com.yuwatang.reservation.Data.*;

/** Presentation settings only: never suppresses inbox history, WeChat or SMS delivery. */
@Service
class DesktopAlerts {
    static final String PERMISSION="desktop-notifications:write";
    static final Set<String> EVENTS=Set.of("appointment.created","appointment.reschedule_requested","appointment.overdue","chat.new");
    static final Set<String> SOUNDS=Set.of("dingdong","soft-alarm");
    final Data d;
    DesktopAlerts(Data d){this.d=d;}
    static void requireAdmin(Admin a){
        if(!a.hq()||!a.roleIds().contains("hq"))throw error(403,"PC 消息提醒配置仅系统超管可维护。");
        a.require(PERMISSION);
    }
    Map<String,Object> effective(){
        var row=d.one("SELECT * FROM desktop_notification_config WHERE id='default'");
        var result=new LinkedHashMap<>(d.object(row.get("configJson")));
        result.put("revision",row.get("revision"));result.put("savedAt",row.get("savedAt"));
        return result;
    }
    @Transactional public Map<String,Object> save(Admin a,Map<String,Object> input){
        requireAdmin(a);
        var row=d.one("SELECT * FROM desktop_notification_config WHERE id='default' FOR UPDATE");
        if(integer(input,"revision",-1)!=integer(row,"revision",0))throw error(409,"PC 提醒配置已被更新，请重新加载后保存。");
        var config=new LinkedHashMap<String,Object>();
        for(String flag:List.of("enabled","desktopEnabled","soundEnabled","speechEnabled")){
            if(!(input.get(flag) instanceof Boolean))throw error(400,"请填写全部 PC 提醒开关。");
            config.put(flag,input.get(flag));
        }
        String sound=text(input,"sound",1,30);if(!SOUNDS.contains(sound))throw error(400,"请选择支持的提示音。");
        Object rawVolume=input.get("volume");
        if(!(rawVolume instanceof Number n)||n.doubleValue()!=n.intValue()||n.intValue()<0||n.intValue()>100)throw error(400,"音量应为 0 至 100 的整数。");
        String speech=text(input,"speechText",1,180);
        if(speech.codePoints().anyMatch(c->Character.isISOControl(c)||c==0x2028||c==0x2029))throw error(400,"播报内容不能包含控制字符或换行。");
        if(!(input.get("events") instanceof List<?> requested)||requested.isEmpty()||requested.size()>EVENTS.size()
                ||requested.stream().anyMatch(e->!(e instanceof String)||!EVENTS.contains(e))
                ||new HashSet<>(requested).size()!=requested.size())throw error(400,"请至少选择一种有效提醒事件，且不能重复。");
        config.put("sound",sound);config.put("volume",((Number)rawVolume).intValue());config.put("speechText",speech);config.put("events",requested);
        d.update("UPDATE desktop_notification_config SET revision=revision+1,config_json=?,saved_at=? WHERE id='default'",d.stringify(config),now());
        d.audit(a,null,"desktop-notifications.save","default","更新 PC 提醒配置；版本="+(integer(row,"revision",0)+1));
        return effective();
    }
}

@RestController
@RequestMapping("/api/admin/desktop-notifications")
class DesktopAlertsApi {
    final AuthService auth;final DesktopAlerts alerts;
    DesktopAlertsApi(AuthService auth,DesktopAlerts alerts){this.auth=auth;this.alerts=alerts;}
    @GetMapping @Permit(DesktopAlerts.PERMISSION) Map<String,Object> state(HttpServletRequest r){DesktopAlerts.requireAdmin(auth.admin(r));return alerts.effective();}
    @PutMapping @Permit(DesktopAlerts.PERMISSION) Map<String,Object> save(HttpServletRequest r,@RequestBody Map<String,Object> input){return alerts.save(auth.admin(r),input);}
    @GetMapping("/effective") @Permit Map<String,Object> effective(HttpServletRequest r){
        var a=auth.admin(r);
        if(!a.permissions().contains("notifications:read")&&!a.permissions().contains("chat:read"))throw error(403,"没有消息查看权限。");
        return alerts.effective();
    }
}
