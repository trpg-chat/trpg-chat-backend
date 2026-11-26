package chat.tabletop;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Shared immutable CoC catalog. WebAccess authenticates all /api paths. */
@RestController
class CocOccupationsController {
    static final String PATH = "/api/characters/coc/occupations";
    private final byte[] catalog;
    private final String etag;

    CocOccupationsController(@Value("classpath:coc/occupations.json") Resource source) throws IOException {
        try (var input = source.getInputStream()) {
            catalog = input.readAllBytes();
        }
        try {
            etag = '"' + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(catalog)) + '"';
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @GetMapping(value = PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> occupations(@RequestHeader(value = "If-None-Match", required = false) String conditional) {
        boolean unchanged = conditional != null && Arrays.stream(conditional.split(","))
                .map(String::trim).anyMatch(value -> "*".equals(value) || etag.equals(value) || ("W/" + etag).equals(value));
        return ResponseEntity.status(unchanged ? HttpStatus.NOT_MODIFIED : HttpStatus.OK)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate())
                .eTag(etag).body(unchanged ? null : catalog);
    }
}
