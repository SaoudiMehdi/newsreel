import com.newsreel.common.model.Actor;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.assertEquals;

/**
 * The actors upsert binds only the fields a record carries (ADR-0048). Driver 4.x statements
 * are immutable, so a dropped reassignment would bind nothing without any compile error;
 * these fakes behave the same way and make that visible.
 */
public class ActorConsumerUpsertTest {

    /** A BoundStatement fake that, like the driver's, returns a new instance from setString. */
    private static BoundStatement bound(Map<Integer, String> values) {
        return (BoundStatement) Proxy.newProxyInstance(BoundStatement.class.getClassLoader(),
                new Class<?>[]{BoundStatement.class}, (proxy, method, args) -> {
                    if (method.getName().equals("setString") && method.getParameterTypes()[0] == int.class) {
                        Map<Integer, String> next = new TreeMap<>(values);
                        next.put((Integer) args[0], (String) args[1]);
                        return bound(next);
                    }
                    if (method.getName().equals("toString")) return values.toString();
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static final PreparedStatement UPSERT = (PreparedStatement) Proxy.newProxyInstance(
            PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
            (proxy, method, args) -> {
                if (method.getName().equals("bind")) return bound(new TreeMap<>());
                throw new UnsupportedOperationException(method.getName());
            });

    @Test
    public void bindsEveryFieldTheRecordCarries() {
        Actor actor = Actor.fromIndex("Q36301", "nm0004266", "Anne Hathaway", "1982-11-12", null, 120, "1813")
                .withDetails("American actress (born 1982)", "Anne Hathaway 2023.jpg");

        assertEquals("{0=Q36301, 1=Anne Hathaway, 2=1982-11-12, 3=nm0004266, 5=120, 6=1813, "
                        + "7=American actress (born 1982), 8=Anne Hathaway 2023.jpg}",
                ActorConsumer.upsertOf(UPSERT, actor).toString());
    }

    @Test
    public void leavesMissingOptionalFieldsUnset() {
        // Unset, not null: a null would delete the stored imdbId, deathDate or tmdbId.
        Actor actor = new Actor("Q1", "No Extras", "1990-01-02");

        assertEquals("{0=Q1, 1=No Extras, 2=1990-01-02}", ActorConsumer.upsertOf(UPSERT, actor).toString());
    }
}
