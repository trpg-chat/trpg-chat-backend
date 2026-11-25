package chat.tabletop;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@PlatformAdmin
class AdminGuide {
    private final Resource guide;

    AdminGuide(@Value("classpath:admin/guide.json") Resource guide) {
        this.guide = guide;
    }

    @GetMapping(value = "/api/admin/guide", produces = MediaType.APPLICATION_JSON_VALUE)
    Resource guide() {
        return guide;
    }
}
