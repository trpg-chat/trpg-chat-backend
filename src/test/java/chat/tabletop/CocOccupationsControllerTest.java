package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;

class CocOccupationsControllerTest {
    @Test
    void servesCompleteImmutableCatalogWithPrivateCaching() throws Exception {
        var controller = new CocOccupationsController(new ClassPathResource("coc/occupations.json"));
        var response = controller.occupations(null);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getHeaders().getCacheControl().contains("private"));
        assertTrue(response.getHeaders().getCacheControl().contains("max-age=3600"));
        var source = new ObjectMapper().readTree(response.getBody());
        assertTrue(source.get("version").asText().startsWith("cy23.3plus-"));
        var occupations = source.get("occupations");
        assertEquals(229, occupations.size());
        var ids = new HashSet<String>();
        for (var occupation : occupations) {
            assertTrue(ids.add(occupation.get("id").asText()));
            assertFalse(occupation.get("name").asText().isBlank());
        }
    }

    @Test
    void honorsStrongWeakAndListedEntityTagsWithoutSendingCatalogAgain() throws Exception {
        var controller = new CocOccupationsController(new ClassPathResource("coc/occupations.json"));
        String etag = controller.occupations(null).getHeaders().getETag();
        for (String condition : new String[] { etag, "W/" + etag, "\"older\", " + etag, "*" }) {
            var response = controller.occupations(condition);
            assertEquals(HttpStatus.NOT_MODIFIED, response.getStatusCode());
            assertEquals(etag, response.getHeaders().getETag());
            assertNull(response.getBody());
        }
        assertEquals(HttpStatus.OK, controller.occupations("\"older\"").getStatusCode());
    }
}
