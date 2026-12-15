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
    static final String VOLUME_PERMISSION="desktop-notifications:volume";
    static final Set<String> EVENTS=Set.of("appointment.created","appointment.reschedule_requested","appointment.overdue","chat.new");
    static final Set<String> SOUNDS=Set.of("dingdong","soft-alarm");
    static final Map<String,String> DEFAULT_SPEECH=Map.of(
        "appointment.created","叮咚，您有一条新的顾客预约消息，请尽快查看！",
        "appointment.reschedule_requested","叮咚，您有一条顾客改约申请，请尽快处理！",
        "appointment.overdue","叮咚，您有一条预约待确认超时提醒，请尽快处理！",
        "chat.new","叮咚，您有一条新的顾客咨询消息，请尽快回复！");
    final Data d;
    DesktopAlerts(Data d){this.d=d;}
    static void requireAdmin(Admin a){
        if(!a.hq()||!a.roleIds().contains("hq"))throw error(403,"PC 消息提醒完整配置仅系统超管可维护。");
        a.require(PERMISSION);
    }
    static void requireVolumeAdmin(Admin a){
        if(!a.hq())throw error(403,"PC 提示音音量仅限总部范围账号维护。");
        a.require(VOLUME_PERMISSION);
    }
    Map<String,Object> volumeState(){
        var row=d.one("SELECT revision,config_json,saved_at FROM desktop_notification_config WHERE id='default'");
        return Map.of("revision",row.get("revision"),"volume",integer(d.object(row.get("configJson")),"volume",60),"savedAt",row.get("savedAt"));
    }
    @Transactional public Map<String,Object> saveVolume(Admin a,Map<String,Object> input){
        requireVolumeAdmin(a);
        var row=d.one("SELECT * FROM desktop_notification_config WHERE id='default' FOR UPDATE");
        if(integer(input,"revision",-1)!=integer(row,"revision",0))throw error(409,"PC 提醒配置已被更新，请重新加载后保存。");
        Object rawVolume=input.get("volume");
        if(!(rawVolume instanceof Number n)||n.doubleValue()!=n.intValue()||n.intValue()<0||n.intValue()>100)throw error(400,"音量应为 0 至 100 的整数。");
        var config=new LinkedHashMap<>(d.object(row.get("configJson")));
        config.put("volume",n.intValue());
        int nextRevision=integer(row,"revision",0)+1;
        String savedAt=now();
        d.update("UPDATE desktop_notification_config SET revision=?,config_json=?,saved_at=? WHERE id='default'",nextRevision,d.stringify(config),savedAt);
        d.audit(a,null,"desktop-notifications.volume","default","调整 PC 提示音音量；版本="+nextRevision);
        return volumeState();
    }
    Map<String,Object> effective(){
        var row=d.one("SELECT * FROM desktop_notification_config WHERE id='default'");
        var result=new LinkedHashMap<>(d.object(row.get("configJson")));
        // Expand legacy JSON on read without changing the operator's saved policy or revision.
        var texts=speechTexts(result);
        result.put("speechTexts",texts);result.put("speechText",texts.get("appointment.created"));
        result.put("revision",row.get("revision"));result.put("savedAt",row.get("savedAt"));
        return result;
    }
    static String speech(Object value){
        if(!(value instanceof String s)||s.trim().isEmpty()||s.length()>180)throw error(400,"每类事件的播报内容应为 1 至 180 字。");
        if(s.codePoints().anyMatch(c->Character.isISOControl(c)||c==0x2028||c==0x2029))throw error(400,"播报内容不能包含控制字符或换行。");
        return s.trim();
    }
    static Map<String,String> speechTexts(Map<String,Object> config){
        var texts=new LinkedHashMap<>(DEFAULT_SPEECH);
        if(config.containsKey("speechTexts")){
            if(!(config.get("speechTexts") instanceof Map<?,?> supplied)||!supplied.keySet().equals(EVENTS))throw error(400,"请为四类提醒事件分别填写播报内容。");
            for(String event:EVENTS)texts.put(event,speech(supplied.get(event)));
        }else texts.put("appointment.created",speech(config.get("speechText")));
        return texts;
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
        Map<String,String> texts;
        if(input.containsKey("speechTexts")){
            texts=speechTexts(input);
            if(input.containsKey("speechText")&&!speech(input.get("speechText")).equals(texts.get("appointment.created")))throw error(400,"新预约播报内容不一致，请重新加载配置。");
        }else{
            // An already-open older admin can update the appointment text without erasing the other three.
            texts=speechTexts(d.object(row.get("configJson")));texts.put("appointment.created",speech(input.get("speechText")));
        }
        if(!(input.get("events") instanceof List<?> requested)||requested.isEmpty()||requested.size()>EVENTS.size()
                ||requested.stream().anyMatch(e->!(e instanceof String)||!EVENTS.contains(e))
                ||new HashSet<>(requested).size()!=requested.size())throw error(400,"请至少选择一种有效提醒事件，且不能重复。");
        config.put("sound",sound);config.put("volume",((Number)rawVolume).intValue());config.put("speechText",texts.get("appointment.created"));config.put("speechTexts",texts);config.put("events",requested);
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
    @GetMapping("/volume") @Permit(DesktopAlerts.VOLUME_PERMISSION) Map<String,Object> volume(HttpServletRequest r){DesktopAlerts.requireVolumeAdmin(auth.admin(r));return alerts.volumeState();}
    @PutMapping("/volume") @Permit(DesktopAlerts.VOLUME_PERMISSION) Map<String,Object> saveVolume(HttpServletRequest r,@RequestBody Map<String,Object> input){return alerts.saveVolume(auth.admin(r),input);}
    @GetMapping("/effective") @Permit Map<String,Object> effective(HttpServletRequest r){
        var a=auth.admin(r);
        if(!a.permissions().contains("notifications:read")&&!a.permissions().contains("chat:read"))throw error(403,"没有消息查看权限。");
        return alerts.effective();
    }
}
