package com.yuwatang.reservation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import java.time.Instant;
import java.util.*;
import static com.yuwatang.reservation.Data.*;

@Service
public class WechatGateway {
    final String appId,secret,serviceId,serviceSecret,customerTemplate,customerReminderTemplate,serviceTemplate,publicUrl;
    final RestClient http;
    final ObjectMapper json;
    static org.springframework.http.client.JdkClientHttpRequestFactory requestFactory(){
        var factory=new org.springframework.http.client.JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(8)).build());
        factory.setReadTimeout(java.time.Duration.ofSeconds(12));
        return factory;
    }
    record Access(String value,Instant expiry){} final Map<String,Access> cache=new HashMap<>();
    @Autowired
    WechatGateway(@Value("${app.wechat.app-id}")String appId,@Value("${app.wechat.secret}")String secret,@Value("${app.wechat.service-app-id}")String serviceId,@Value("${app.wechat.service-secret}")String serviceSecret,@Value("${app.wechat.customer-template}")String customerTemplate,@Value("${app.wechat.customer-reminder-template:}")String customerReminderTemplate,@Value("${app.wechat.service-template}")String serviceTemplate,@Value("${app.public-url}")String publicUrl,ObjectMapper json){this(appId,secret,serviceId,serviceSecret,customerTemplate,customerReminderTemplate,serviceTemplate,publicUrl,json,RestClient.builder().requestFactory(requestFactory()).build());}
    WechatGateway(String appId,String secret,String serviceId,String serviceSecret,String customerTemplate,String customerReminderTemplate,String serviceTemplate,String publicUrl,ObjectMapper json,RestClient http){this.appId=appId;this.secret=secret;this.serviceId=serviceId;this.serviceSecret=serviceSecret;this.customerTemplate=customerTemplate;this.customerReminderTemplate=customerReminderTemplate;this.serviceTemplate=serviceTemplate;this.publicUrl=publicUrl;this.json=json;this.http=http;}
    List<String> customerTemplates(){return java.util.stream.Stream.of(customerTemplate,customerReminderTemplate).filter(t->!t.isBlank()).distinct().toList();}
    String customerTemplate(String event){return event.equals("appointment.reminder")?customerReminderTemplate:customerTemplate;}
    String customerMapping(String event){return event.equals("appointment.reminder")&&!customerReminderTemplate.isBlank()&&!customerReminderTemplate.equals(customerTemplate)?"customerReminderTemplateMapping":"customerTemplateMapping";}
    static class ExchangeException extends ResponseStatusException {
        final String category;
        ExchangeException(String category,String reason){super(org.springframework.http.HttpStatus.BAD_GATEWAY,reason);this.category=category;}
    }
    static ExchangeException transportFailure(RestClientException failure){
        if(failure instanceof RestClientResponseException response){int status=response.getStatusCode().value();return new ExchangeException("HTTP_"+status,"微信接口返回 HTTP "+status+"。");}
        // Never copy exception messages: HTTP client exceptions can include access_token URLs.
        Throwable cause=failure;
        for(int depth=0;cause!=null&&depth<12;depth++,cause=cause.getCause()){
            if(cause instanceof java.net.http.HttpConnectTimeoutException)return new ExchangeException("CONNECT_TIMEOUT","连接微信接口超时。");
            if(cause instanceof java.net.http.HttpTimeoutException||cause instanceof java.net.SocketTimeoutException)return new ExchangeException("READ_TIMEOUT","等待微信接口响应超时。");
            if(cause instanceof java.net.UnknownHostException)return new ExchangeException("DNS_FAILURE","服务器无法解析微信接口域名。");
            if(cause instanceof javax.net.ssl.SSLException)return new ExchangeException("TLS_FAILURE","服务器与微信接口的 TLS 连接失败。");
            if(cause instanceof java.net.ConnectException)return new ExchangeException("CONNECT_FAILURE","服务器无法连接微信接口。");
        }
        return new ExchangeException("TRANSPORT_IO","服务器与微信接口的连接中断或响应读取失败。");
    }
    Map<String,Object> response(byte[] body){
        // Some WeChat endpoints return a JSON object with a text/plain content type.
        // Parse the payload explicitly instead of selecting a converter by that header.
        if(body==null||body.length==0)throw new ExchangeException("EMPTY_RESPONSE","微信接口未返回响应内容。");
        try{Map<String,Object> result=json.readValue(body,new TypeReference<>(){});if(result==null)throw new IllegalArgumentException();return result;}
        catch(java.io.IOException|IllegalArgumentException e){throw new ExchangeException("INVALID_RESPONSE","微信接口返回的内容无法解析。");}
    }
    Map<String,Object> get(String url){try{return response(http.get().uri(url).retrieve().body(byte[].class));}catch(RestClientException e){throw transportFailure(e);}}
    Map<String,Object> post(String url,Map<String,Object> body){
        // WeChat rejects chunked POST bodies with HTTP 412. Serialize once so the
        // JDK request publisher knows the exact UTF-8 byte length before sending.
        byte[] payload;
        try{payload=json.writeValueAsBytes(body);}catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new ExchangeException("INVALID_REQUEST","微信请求内容无法生成 JSON。");}
        try{return response(http.post().uri(url).contentType(MediaType.APPLICATION_JSON).contentLength(payload.length).body(payload).retrieve().body(byte[].class));}
        catch(RestClientException e){throw transportFailure(e);}
    }
    String login(String code){if(appId.isBlank()||secret.isBlank())throw error(503,"小程序登录尚未配置，请联系管理员完成微信账号接入。");var r=get("https://api.weixin.qq.com/sns/jscode2session?appid="+enc(appId)+"&secret="+enc(secret)+"&js_code="+enc(code)+"&grant_type=authorization_code");if(!r.containsKey("openid"))throw error(401,"微信登录未完成，请重新进入小程序。");return str(r,"openid");}
    String oauth(String code){if(serviceId.isBlank()||serviceSecret.isBlank())throw error(503,"服务号尚未配置。");var r=get("https://api.weixin.qq.com/sns/oauth2/access_token?appid="+enc(serviceId)+"&secret="+enc(serviceSecret)+"&code="+enc(code)+"&grant_type=authorization_code");if(!r.containsKey("openid"))throw error(400,"微信授权未完成，请重新生成绑定链接。");String openid=str(r,"openid");var follow=get("https://api.weixin.qq.com/cgi-bin/user/info?access_token="+enc(access(true))+"&openid="+enc(openid)+"&lang=zh_CN");if(integer(follow,"subscribe",0)!=1)throw error(400,"请先关注品牌服务号，再重新绑定。");return openid;}
    synchronized String access(boolean service){String k=service?"service":"mini";var c=cache.get(k);if(c!=null&&Instant.now().isBefore(c.expiry))return c.value;String id=service?serviceId:appId,sec=service?serviceSecret:secret;if(id.isBlank()||sec.isBlank())throw error(503,"微信应用密钥未配置，请检查服务器的 AppID 和 AppSecret。");var r=get("https://api.weixin.qq.com/cgi-bin/token?grant_type=client_credential&appid="+enc(id)+"&secret="+enc(sec));String value=str(r,"access_token");if(value.isBlank())throw error(502,"微信 access_token 获取失败。"+failureReason(integer(r,"errcode",-1)));cache.put(k,new Access(value,Instant.now().plusSeconds(Math.max(60,integer(r,"expires_in",7200)-300))));return value;}
    String phoneNumber(String code){
        var result=post("https://api.weixin.qq.com/wxa/business/getuserphonenumber?access_token="+enc(access(false)),Map.of("code",code));
        int errorCode=integer(result,"errcode",-1);
        if(errorCode!=0){
            if(Set.of(40001,40014,42001).contains(errorCode))invalidateAccess(false);
            String reason=switch(errorCode){
                case 40029 -> "手机号授权已过期或已使用，请重新点击微信手机号授权。";
                case 45011 -> "微信手机号授权请求过于频繁，请稍后重试。";
                case 48001 -> "小程序未开通手机号接口权限，请在微信后台检查认证与接口权限。";
                case 40001,40014,42001 -> "微信凭证已失效，请重新点击手机号授权。";
                default -> "微信未完成手机号授权，请检查小程序手机号接口权限、额度和配置。";
            };
            throw error(502,reason+"（微信错误码 "+errorCode+"）");
        }
        Object value=result.get("phone_info");
        if(!(value instanceof Map<?,?> info))throw error(502,"微信未返回有效的手机号资料，请重新授权。");
        String phone=Objects.toString(info.get("purePhoneNumber"),""),country=Objects.toString(info.get("countryCode"),"");
        if(!country.equals("86")||!phone.matches("1[3-9]\\d{9}"))throw error(400,"当前预约联系仅支持中国大陆11位手机号，请选择对应号码。");
        if(info.get("watermark") instanceof Map<?,?> watermark&&!appId.equals(Objects.toString(watermark.get("appid"),"")))throw error(502,"手机号授权与当前小程序不一致，请重新授权。");
        return phone;
    }
    /** Unlimited mini-program code. Success is image bytes; failures are a JSON body with errcode. */
    byte[] miniProgramCode(String scene,String page,String version){
        byte[] payload,body;
        try{payload=json.writeValueAsBytes(Map.of("scene",scene,"page",page,"check_path",version.equals("release"),"env_version",version,"width",860));}
        catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new ExchangeException("INVALID_REQUEST","微信请求内容无法生成 JSON。");}
        try{body=http.post().uri("https://api.weixin.qq.com/wxa/getwxacodeunlimit?access_token="+enc(access(false))).contentType(MediaType.APPLICATION_JSON).contentLength(payload.length).body(payload).retrieve().body(byte[].class);}
        catch(RestClientException e){throw transportFailure(e);}
        if(body!=null&&body.length>3&&((body[0]==(byte)0x89&&body[1]=='P')||(body[0]==(byte)0xff&&body[1]==(byte)0xd8)))return body;
        int code=integer(response(body),"errcode",-1);
        if(Set.of(40001,40014,42001).contains(code))invalidateAccess(false);
        throw error(502,code==41030?"当前线上版本还没有抽奖页面，请先发布包含该页面的小程序，或改用体验版二维码。":"微信未生成小程序码（错误码 "+code+"），请稍后重试。");
    }
    synchronized void invalidateAccess(boolean service){cache.remove(service?"service":"mini");}
    List<Map<String,Object>> notificationTemplates(boolean service){
        String path=service?"cgi-bin/template/get_all_private_template":"wxaapi/newtmpl/gettemplate";
        var result=get("https://api.weixin.qq.com/"+path+"?access_token="+enc(access(service)));
        int code=integer(result,"errcode",0);
        if(code!=0){if(Set.of(40001,40014,42001).contains(code))invalidateAccess(service);throw error(502,"微信模板检查失败（错误码 "+code+"），请检查账号权限和凭证配置。");}
        Object rows=result.get(service?"template_list":"data");
        if(!(rows instanceof List<?> list))throw error(502,"微信没有返回可用的模板列表，请检查账号权限。");
        return list.stream().filter(Map.class::isInstance).map(value->json.convertValue(value,new TypeReference<Map<String,Object>>(){})).toList();
    }
    static String failureReason(int code){return "微信错误码 "+code+"："+switch(code){
        case 40013 -> "AppID 无效，请核对小程序 AppID。";
        case 40125 -> "AppSecret 无效，请核对服务器密钥配置。";
        case 40164 -> "服务器出口 IP 不在微信 IP 白名单，请在小程序后台添加。";
        case 40001,40014,42001 -> "access_token 无效或已过期，请检查是否有其他系统共用此小程序并重复获取凭证。";
        case 48001 -> "当前小程序没有此接口权限，请检查客服功能权限。";
        case 45015 -> "微信回复窗口已过期，请等待客户再次发送消息。";
        case 45047 -> "微信客服可回复条数已用完，请等待客户再次发送消息。";
        case 40003 -> "客户 OpenID 无效，请检查消息与小程序账号是否一致。";
        case -1 -> "微信暂未提供明确错误原因，请稍后检查服务状态。";
        default -> "微信未接受请求，请按此错误码检查客服接口配置。";
    };}
    static class CustomerSendNotAttemptedException extends RuntimeException {
        CustomerSendNotAttemptedException(String reason){super(reason);}
    }
    static class NotificationNotAttemptedException extends RuntimeException {
        NotificationNotAttemptedException(String reason){super(reason);}
    }
    Map<String,Object> send(boolean service,String recipient,String template,Map<String,Object> data,String appointment){
        String token;
        try{token=access(service);}catch(ResponseStatusException e){throw new NotificationNotAttemptedException("通知尚未提交微信："+e.getReason());}
        Map<String,Object> body=new LinkedHashMap<>();body.put("touser",recipient);body.put("template_id",template);body.put("data",data);
        if(service){if(publicUrl.startsWith("https://"))body.put("url",publicUrl.replaceAll("/+$","")+"/admin?appointment="+enc(appointment));}
        else body.put("page","pages/orders/index?id="+appointment);
        return post("https://api.weixin.qq.com/cgi-bin/"+(service?"message/template/send":"message/subscribe/send")+"?access_token="+enc(token),body);
    }
    Map<String,Object> sendCustomerText(String openid,String content){
        String token;
        try{token=access(false);}catch(ResponseStatusException e){throw new CustomerSendNotAttemptedException("消息尚未提交微信："+e.getReason());}
        return post("https://api.weixin.qq.com/cgi-bin/message/custom/send?access_token="+enc(token),Map.of("touser",openid,"msgtype","text","text",Map.of("content",content)));
    }
    Map<String,Object> sendCustomerMedia(String openid,ChatAttachments.Upload upload){
        if(!upload.kind().equals("image"))throw new CustomerSendNotAttemptedException("小程序微信客服视频需通过播放卡片发送。");
        String token,media;
        try{
            token=access(false);
            media=uploadCustomerMedia(token,upload.kind(),upload.bytes(),upload.mime(),"attachment."+upload.extension());
        }catch(ResponseStatusException e){throw new CustomerSendNotAttemptedException("附件尚未发送给客户："+e.getReason());}
        var payload=new LinkedHashMap<String,Object>();payload.put("media_id",media);
        return post("https://api.weixin.qq.com/cgi-bin/message/custom/send?access_token="+enc(token),Map.of("touser",openid,"msgtype",upload.kind(),upload.kind(),payload));
    }
    Map<String,Object> sendCustomerVideoCard(String openid,Map<String,String> card){
        // Mini-program customer service supports link cards, not the official-account video type.
        String token;
        try{token=access(false);}catch(ResponseStatusException e){throw new CustomerSendNotAttemptedException("视频尚未发送给客户："+e.getReason());}
        return post("https://api.weixin.qq.com/cgi-bin/message/custom/send?access_token="+enc(token),Map.of("touser",openid,"msgtype","link","link",card));
    }
    String uploadCustomerMedia(String token,String kind,byte[] bytes,String mime,String filename){
        // Serialize multipart explicitly too: WeChat rejects chunked request bodies with HTTP 412.
        String boundary="yht"+UUID.randomUUID().toString().replace("-","");
        var out=new java.io.ByteArrayOutputStream();
        try{
            out.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"media\"; filename=\""+filename+"\"\r\nContent-Type: "+mime+"\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            out.write(bytes);out.write(("\r\n--"+boundary+"--\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }catch(java.io.IOException e){throw new ExchangeException("INVALID_REQUEST","微信附件内容无法生成。");}
        byte[] body=out.toByteArray();Map<String,Object> result;
        try{result=response(http.post().uri("https://api.weixin.qq.com/cgi-bin/media/upload?access_token="+enc(token)+"&type="+enc(kind))
            .contentType(MediaType.parseMediaType("multipart/form-data; boundary="+boundary)).contentLength(body.length).body(body).retrieve().body(byte[].class));}
        catch(RestClientException e){throw transportFailure(e);}
        int code=integer(result,"errcode",0);String media=str(result,"media_id");if(kind.equals("thumb")&&media.isBlank())media=str(result,"thumb_media_id");
        if(code!=0)throw error(502,"微信素材上传失败。"+failureReason(code));
        if(media.isBlank())throw error(502,"微信素材上传未返回素材标识，请重新选择附件。");
        return media;
    }
    byte[] customerImage(String mediaId){try{var response=http.get().uri("https://api.weixin.qq.com/cgi-bin/media/get?access_token="+enc(access(false))+"&media_id="+enc(mediaId)).retrieve().toEntity(byte[].class);byte[] bytes=response.getBody();String type=Objects.toString(response.getHeaders().getContentType(),"");if(bytes==null||bytes.length>10*1024*1024||!type.startsWith("image/"))throw error(410,"微信图片已过期或暂不可用。");return bytes;}catch(org.springframework.web.client.RestClientException e){throw error(502,"图片读取失败，请稍后重试。");}}
    static String enc(String text){return java.net.URLEncoder.encode(text,java.nio.charset.StandardCharsets.UTF_8);}
    byte[] customerVideo(String mediaId){
        try{
            var response=http.get().uri("https://api.weixin.qq.com/cgi-bin/media/get?access_token="+enc(access(false))+"&media_id="+enc(mediaId)).retrieve().toEntity(byte[].class);
            byte[] bytes=response.getBody();String type=Objects.toString(response.getHeaders().getContentType(),"");
            if(bytes==null||bytes.length>ChatAttachments.VIDEO_LIMIT||!(type.startsWith("video/")||type.startsWith("application/octet-stream")))throw error(410,"微信视频已过期或暂不可用。");
            return bytes;
        }catch(RestClientException e){throw error(502,"视频读取失败，请稍后重试。");}
    }
}
