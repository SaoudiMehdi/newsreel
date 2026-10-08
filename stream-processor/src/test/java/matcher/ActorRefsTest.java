package matcher;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class ActorRefsTest {

    @Test
    public void subjectsFirstThenById() {
        Map<String, RoleClassifier.Role> roles = new LinkedHashMap<>();
        roles.put("Q9", RoleClassifier.Role.MENTIONED);
        roles.put("Q5", RoleClassifier.Role.SUBJECT);
        roles.put("Q2", RoleClassifier.Role.MENTIONED);
        roles.put("Q7", RoleClassifier.Role.SUBJECT);

        assertEquals("Q5:subject Q7:subject Q2:mentioned Q9:mentioned", ActorRefs.encode(roles));
    }

    @Test
    public void theOrderOfTheInputDoesNotMatter() {
        Map<String, RoleClassifier.Role> a = new LinkedHashMap<>();
        a.put("Q1", RoleClassifier.Role.SUBJECT);
        a.put("Q3", RoleClassifier.Role.MENTIONED);
        Map<String, RoleClassifier.Role> b = new LinkedHashMap<>();
        b.put("Q3", RoleClassifier.Role.MENTIONED);
        b.put("Q1", RoleClassifier.Role.SUBJECT);

        assertEquals(ActorRefs.encode(a), ActorRefs.encode(b));
    }
}
