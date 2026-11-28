package com.yuwatang.reservation;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import static com.yuwatang.reservation.Data.*;

/** Local passive replies only. Does not publish menus, send templates or call external APIs. */
@Service
class ServiceAutoReplies {
    static final String TABLE="wechat_service_reply_config";
    static final Set<String> RESERVED=Set.of("余额","查余额","会员余额","balance","解绑","解除绑定");
    static final String CONTACT_BALANCE_TEXT="您好，会员余额请联系您办卡或最近消费的门店，由门店为您核对。感谢您的理解与支持。";
    final Data d;
    ServiceAutoReplies(Data d){this.d=d;}
    record Match(String trigger,String name,String content,boolean system){}
    static String key(String text){return Normalizer.normalize(text,Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);}
    static boolean balanceCommand(String text){return Set.of("余额","查余额","会员余额","balance").contains(key(text));}
    static boolean systemCommand(String text){String k=key(text);return RESERVED.contains(k)||k.startsWith("绑定");}
    Map<String,Object> row(boolean lock){return d.one("SELECT * FROM "+TABLE+" WHERE id='default'"+(lock?" FOR UPDATE":""));}
    static Map<String,Object> defaultBalance(){return Map.of("mode","QUERY","content",CONTACT_BALANCE_TEXT);}
    Map<String,Object> withDefaults(Map<String,Object> config){var result=new LinkedHashMap<>(config);result.putIfAbsent("balance",defaultBalance());return result;}
    Map<String,Object> config(){return withDefaults(d.object(row(false).get("configJson")));}
    static void allowed(Admin actor,String permission){AdminService.hq(actor);actor.require("service-replies:read");actor.require(permission);}
    Map<String,Object> state(Admin actor){
        allowed(actor,"service-replies:read");var row=row(false);var result=new LinkedHashMap<String,Object>();
        result.put("revision",row.get("revision"));result.put("config",withDefaults(d.object(row.get("configJson"))));result.put("savedAt",str(row,"savedAt"));
        result.put("recent",d.rows("SELECT trigger_type,rule_name,replied,created_at FROM wechat_service_reply_event WHERE created_at>=? ORDER BY created_at DESC,receipt_key DESC LIMIT 30",java.time.OffsetDateTime.now(ZONE).minusDays(30).toString()));
        return result;
    }
    @Transactional public Map<String,Object> save(Admin actor,Map<String,Object> input){
        allowed(actor,"service-replies:write");var row=row(true);
        if(integer(input,"revision",-1)!=integer(row,"revision",0))throw error(409,"自动回复配置已被其他人修改，请重新加载后核对再保存。");
        var incoming=new LinkedHashMap<>(d.object(input.get("config")));
        // Older admin tabs omit this field. Preserve the current policy rather than
        // silently resuming balance disclosure after a welcome/keyword edit.
        incoming.putIfAbsent("balance",withDefaults(d.object(row.get("configJson"))).get("balance"));
        var config=normalize(incoming);
        d.update("UPDATE "+TABLE+" SET revision=revision+1,config_json=?,saved_at=? WHERE id='default'",d.stringify(config),now());
        d.audit(actor,null,"service-replies.save","service","保存服务号自动回复配置；规则数="+((List<?>)config.get("rules")).size()+"；总开关="+config.get("enabled")+"；余额模式="+str(d.object(config.get("balance")),"mode"));
        return state(actor);
    }
    Map<String,Object> normalize(Map<String,Object> input){
        if(d.stringify(input).getBytes(StandardCharsets.UTF_8).length>120000)throw error(400,"自动回复配置过大。");
        var out=new LinkedHashMap<String,Object>();out.put("enabled",flag(input,"enabled"));
        var balance=input.containsKey("balance")?d.object(input.get("balance")):defaultBalance();String balanceMode=str(balance,"mode");
        if(!Set.of("QUERY","CONTACT").contains(balanceMode))throw error(400,"请选择自动查询余额或回复咨询门店。");
        out.put("balance",Map.of("mode",balanceMode,"content",replyText(balance,balanceMode.equals("CONTACT"))));
        for(String type:List.of("welcome","fallback")){
            var value=d.object(input.get(type));boolean on=flag(value,"enabled");String text=replyText(value,on);
            out.put(type,Map.of("enabled",on,"content",text));
        }
        if(!(input.get("rules") instanceof List<?> rules)||rules.size()>50)throw error(400,"最多可配置50条自动回复规则。");
        var ids=new HashSet<String>();var result=new ArrayList<Map<String,Object>>();
        for(Object item:rules){
            var r=d.object(item);String id=text(r,"id",1,64),name=text(r,"name",1,80),kind=str(r,"kind"),match=str(r,"match");
            if(!id.matches("[A-Za-z0-9_-]+")||!ids.add(id))throw error(400,"规则编号无效或重复。");
            if(!Set.of("KEYWORD","MENU").contains(kind)||!Set.of("EXACT","CONTAINS").contains(match)||(kind.equals("MENU")&&!match.equals("EXACT")))throw error(400,"请选择有效的关键词或菜单匹配方式。");
            if(!(r.get("keywords") instanceof List<?> words)||words.isEmpty()||words.size()>20)throw error(400,"每条规则需填写1至20个关键词或菜单事件标识。");
            var keywords=new ArrayList<String>();var unique=new HashSet<String>();
            for(Object word:words){
                if(!(word instanceof String s)||s.strip().isBlank()||s.strip().length()>64||s.codePoints().anyMatch(Character::isISOControl))throw error(400,"关键词或事件标识需为1至64字的单行文字。");
                String value=((String)word).strip();String identity=kind.equals("MENU")?value:key(value);
                if(!unique.add(identity))throw error(400,"同一规则中的关键词不能重复。");
                if((kind.equals("KEYWORD")&&systemCommand(value))||(kind.equals("MENU")&&value.equals("MEMBER_BALANCE")))throw error(400,"余额及 MEMBER_BALANCE 请在“会员余额回复”中设置；绑定、解绑为系统保留指令，不能设置普通规则覆盖。");
                keywords.add(value);
            }
            boolean enabled=flag(r,"enabled");result.add(Map.of("id",id,"name",name,"enabled",enabled,"kind",kind,"match",match,"keywords",keywords,"content",replyText(r,enabled)));
        }
        out.put("rules",result);return out;
    }
    static boolean flag(Map<String,Object> value,String key){if(!(value.get(key) instanceof Boolean))throw error(400,"开关格式不正确："+key);return Boolean.TRUE.equals(value.get(key));}
    static String replyText(Map<String,Object> value,boolean required){
        if(!(value.get("content") instanceof String s))throw error(400,"回复内容必须为文字。");
        String text=s.strip();
        if((required&&text.isBlank())||text.getBytes(StandardCharsets.UTF_8).length>2000||text.codePoints().anyMatch(c->(c<32&&c!=10&&c!=13&&c!=9)||(c>=0xd800&&c<=0xdfff)||c==0xfffe||c==0xffff))throw error(400,"启用的回复不能为空，且最多2000字节（约666个汉字），不能包含无效控制字符。");
        return text;
    }
    Match match(Map<String,Object> config,String type,String content,String eventKey){
        if((type.equals("TEXT")&&balanceCommand(content))||(type.equals("MENU")&&eventKey.equals("MEMBER_BALANCE"))){
            var balance=d.object(config.get("balance"));
            if(str(balance,"mode").equals("CONTACT"))return new Match("SYSTEM","会员余额咨询门店",str(balance,"content"),false);
        }
        if((type.equals("TEXT")&&systemCommand(content))||(type.equals("MENU")&&eventKey.equals("MEMBER_BALANCE")))return new Match("SYSTEM","系统会员指令","由现有会员余额、绑定或解绑流程处理；预览不会读取或返回客户余额。",true);
        if(!bool(config,"enabled"))return new Match(type,"自动回复已关闭","",false);
        if(type.equals("SUBSCRIBE"))return block(config,"welcome","关注欢迎语",type);
        if(!Set.of("TEXT","MENU").contains(type))return new Match(type,"事件不触发自动回复","",false);
        for(Object value:(List<?>)config.get("rules")){
            var rule=d.object(value);if(!bool(rule,"enabled")||!str(rule,"kind").equals(type.equals("TEXT")?"KEYWORD":"MENU"))continue;
            for(String word:d.strings(rule.get("keywords"))){
                boolean matched=type.equals("MENU")?word.equals(eventKey):str(rule,"match").equals("EXACT")?key(word).equals(key(content)):key(content).contains(key(word));
                if(matched)return new Match(type,str(rule,"name"),str(rule,"content"),false);
            }
        }
        return type.equals("TEXT")?block(config,"fallback","未匹配文字回复",type):new Match(type,"菜单事件未匹配","",false);
    }
    Match block(Map<String,Object> config,String key,String name,String trigger){var block=d.object(config.get(key));return new Match(trigger,bool(block,"enabled")?name:name+"已关闭",bool(block,"enabled")?str(block,"content"):"",false);}
    Map<String,Object> preview(Admin actor,Map<String,Object> input){
        allowed(actor,"service-replies:read");String type=str(input,"type");if(!Set.of("TEXT","MENU","SUBSCRIBE").contains(type))throw error(400,"请选择文字、关注或菜单事件。");
        String text=text(input,"text",0,1000),eventKey=text(input,"eventKey",0,128);if(type.equals("TEXT")&&text.isBlank()||type.equals("MENU")&&eventKey.isBlank())throw error(400,"请填写测试文字或菜单事件标识。");
        var config=config();
        if(input.containsKey("config")){var incoming=new LinkedHashMap<>(d.object(input.get("config")));incoming.putIfAbsent("balance",config.get("balance"));config=normalize(incoming);}
        var match=match(config,type,text,eventKey);
        return Map.of("trigger",match.trigger(),"ruleName",match.name(),"content",match.content(),"systemCommand",match.system(),"willReply",!match.content().isBlank(),"simulated",true);
    }
    void record(String receipt,String trigger,String name,boolean replied){
        d.update("DELETE FROM wechat_service_reply_event WHERE created_at<?",java.time.OffsetDateTime.now(ZONE).minusDays(30).toString());
        d.update("INSERT INTO wechat_service_reply_event SELECT ?,?,?,?,? WHERE NOT EXISTS (SELECT 1 FROM wechat_service_reply_event WHERE receipt_key=?)",receipt,trigger,name,replied,now(),receipt);
    }
}

@RestController @RequestMapping("/api/admin/service-replies")
class ServiceAutoReplyApi {
    final AuthService auth;final ServiceAutoReplies replies;final MemberServiceMessages messages;final WechatGateway wx;
    ServiceAutoReplyApi(AuthService auth,ServiceAutoReplies replies,MemberServiceMessages messages,WechatGateway wx){this.auth=auth;this.replies=replies;this.messages=messages;this.wx=wx;}
    Map<String,Object> state(Admin actor){var state=replies.state(actor);state.put("serviceAppId",wx.serviceId);state.put("callbackConfigured",messages.enabled);state.put("callbackUrl",wx.publicUrl.isBlank()?"":wx.publicUrl.replaceAll("/+$","")+"/api/wechat/service/messages");state.put("secureMode",!messages.codec.allowPlaintext);return state;}
    @GetMapping @Permit("service-replies:read") Map<String,Object> get(HttpServletRequest request){return state(auth.admin(request));}
    @PutMapping @Permit("service-replies:write") Map<String,Object> save(HttpServletRequest request,@RequestBody Map<String,Object> input){var actor=auth.admin(request);replies.save(actor,input);return state(actor);}
    @PostMapping("/preview") @Permit("service-replies:read") Map<String,Object> preview(HttpServletRequest request,@RequestBody Map<String,Object> input){return replies.preview(auth.admin(request),input);}
}
