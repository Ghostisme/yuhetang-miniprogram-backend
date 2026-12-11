package com.yuwatang.reservation;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/internal/ku52-sync/discovery")
class Ku52DiscoveryApi {
    final Ku52MemberSync sync;final Ku52MemberDiscovery discovery;
    Ku52DiscoveryApi(Ku52MemberSync sync,Ku52MemberDiscovery discovery){this.sync=sync;this.discovery=discovery;}
    @PostMapping("/import") Map<String,Object> accept(@RequestHeader(value="X-YHT-Sync-Key",required=false) String key,@RequestBody Map<String,Object> in){sync.authorize(key);return discovery.accept(in);}
    @PostMapping("/status") Map<String,Object> status(@RequestHeader(value="X-YHT-Sync-Key",required=false) String key){sync.authorize(key);return discovery.overview();}
    @PostMapping("/reviews") Map<String,Object> reviews(@RequestHeader(value="X-YHT-Sync-Key",required=false) String key,@RequestBody Map<String,Object> in){sync.authorize(key);return discovery.reviews(in);}
}
