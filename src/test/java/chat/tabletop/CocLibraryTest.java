package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class CocLibraryTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void rejectsUnknownKindsFieldsAndContentThatWillNotFitAnEmptyCardSection() {
        var library = new CocLibrary(null, json);
        var data = json.createObjectNode().put("name", "Record");
        fails(400, () -> library.create(1, new CocLibrary.InputEntry("MYTHOS", data, null)));
        fails(400, () -> library.create(1, new CocLibrary.InputEntry("ITEM", data.deepCopy().put("effect", "Details"), null)));
        fails(400, () -> library.create(1, new CocLibrary.InputEntry("ITEM", data.deepCopy().put("slots", 3), null)));
        fails(400, () -> library.create(1, new CocLibrary.InputEntry("ITEM", data.deepCopy().put("name", " "), null)));
        fails(400, () -> library.create(1, new CocLibrary.InputEntry("SPELL", data.deepCopy().put("effect", "\n".repeat(2000)), null)));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TRPG_TEST_POSTGRES_URL", matches = ".+")
    void personalLibraryIsIsolatedAndExistingCardCopiesSurviveChanges() throws Exception {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("TRPG_TEST_POSTGRES_URL"));
        if (System.getenv("TRPG_TEST_POSTGRES_PASSWORD") != null) source.setPassword(System.getenv("TRPG_TEST_POSTGRES_PASSWORD"));
        String schema = "test_library_" + UUID.randomUUID().toString().replace("-", "");
        source.setCurrentSchema(schema);
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            var flyway = Flyway.configure().dataSource(source).defaultSchema(schema)
                    .configuration(Map.of("flyway.postgresql.transactional.lock", "false"));
            flyway.target("29").load().migrate();
            var db = new Database(jdbc);
            var cards = new PersonalCharacters(db, json);
            long owner = user(db, "owner"), other = user(db, "other");
            var legacy = cards.create(owner, new PersonalCharacters.SheetInput("Old investigator", "COC7", null,
                    json.createObjectNode().put("equipment", "Old notes"), null));
            flyway.target("30").load().migrate();
            assertEquals(legacy.get("data"), cards.list(owner).getFirst().get("data"));

            var library = new CocLibrary(db, json);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            var data = json.createObjectNode().put("name", " Lens ").put("condition", "Original");
            var lens = library.create(owner, new CocLibrary.InputEntry("ITEM", data, null));
            assertEquals("Lens", lens.data().get("name").asText());
            library.create(owner, new CocLibrary.InputEntry("WEAPON", json.createObjectNode().put("name", "Prop").put("skill","Demo"), null));
            library.create(owner, new CocLibrary.InputEntry("SPELL", json.createObjectNode().put("name", "Light").put("effect","A glow"), null));
            assertEquals(3, library.list(owner).size());
            assertTrue(library.list(other).isEmpty());
            assertEquals(lens, library.get(owner, lens.id()));
            fails(404, () -> library.get(other, lens.id()));
            fails(404, () -> library.update(other, lens.id(), new CocLibrary.InputEntry("ITEM", data, 1)));
            fails(404, () -> library.delete(other, lens.id(), 1));
            fails(400, () -> library.update(owner, lens.id(), new CocLibrary.InputEntry("SPELL", data, 1)));

            for (String name : List.of("Investigator A", "Investigator B")) {
                var snapshot = lens.data().deepCopy().put("id", UUID.randomUUID().toString());
                cards.create(owner, new PersonalCharacters.SheetInput(name, "COC7", null,
                        json.createObjectNode().put("coc_item_records", json.createArrayNode().add(snapshot).toString()), null));
            }
            var ready = new CyclicBarrier(2);
            Callable<Integer> edit = () -> {
                ready.await();
                try {
                    return tx.execute(status -> library.update(owner, lens.id(),
                            new CocLibrary.InputEntry("ITEM", data.deepCopy().put("condition", "Revised"), 1)).revision());
                } catch (ApiException conflict) {
                    return conflict.status;
                }
            };
            try (var pool = Executors.newFixedThreadPool(2)) {
                var results = pool.invokeAll(List.of(edit, edit));
                assertEquals(Set.of(2, 409), Set.of(results.get(0).get(), results.get(1).get()));
            }
            fails(409, () -> library.delete(owner, lens.id(), 1));
            assertEquals("Revised", library.get(owner, lens.id()).data().get("condition").asText());
            tx.executeWithoutResult(status -> library.delete(owner, lens.id(), 2));
            fails(404, () -> library.get(owner, lens.id()));

            var snapshots = cards.list(owner).stream().filter(card -> !card.get("id").equals(legacy.get("id")))
                    .map(card -> ((JsonNode) card.get("data")).get("coc_item_records").asText()).toList();
            assertEquals(2, snapshots.size());
            assertNotEquals(snapshots.get(0), snapshots.get(1));
            for (var snapshot : snapshots) assertEquals("Original", json.readTree(snapshot).get(0).get("condition").asText());
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static long user(Database db, String name) {
        return (long) db.one("INSERT INTO users(email,password_hash,name) VALUES (?,'test',?) RETURNING id",
                name + "@example.invalid", name).get("id");
    }

    private static void fails(int status, Executable operation) {
        assertEquals(status, assertThrows(ApiException.class, operation).status);
    }
}
