package matcher;

import matcher.RoleClassifier.Role;
import org.junit.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class RoleClassifierTest {

    private static NameIndex index() {
        NameIndex index = new NameIndex();
        index.put("nm6073955", "Florence Pugh", 80);
        index.put("nm0276169", "Tom Holland", 12);   // the scriptwriter, born 1943
        index.put("nm4043618", "Tom Holland", 95);   // the actor, born 1996
        index.put("nm0424848", "Dakota Johnson", 70);
        return index;
    }

    private static Map<String, Role> classify(String title, String summary) {
        NameIndex index = index();
        return RoleClassifier.classify(index.match(title), index.match(summary), index);
    }

    @Test
    public void headlineNamesAreSubjectsAndSummaryOnlyNamesAreMentions() {
        Map<String, Role> roles = classify("Florence Pugh Talks Her Next Role", "She stars alongside Dakota Johnson.");
        assertEquals(Map.of("nm6073955", Role.SUBJECT, "nm0424848", Role.MENTIONED), roles);
    }

    @Test
    public void aNameInBothTitleAndSummaryIsASubject() {
        assertEquals(Role.SUBJECT, classify("Florence Pugh Wins", "Florence Pugh thanked the jury.").get("nm6073955"));
    }

    @Test
    public void onlyTheBestKnownNamesakeIsKept() {
        Map<String, Role> roles = classify("Florence Pugh Thanks Tom Holland for Her Casting", "");
        assertEquals(Role.SUBJECT, roles.get("nm4043618"));
        assertFalse("the 1943 scriptwriter is dropped", roles.containsKey("nm0276169"));
        assertEquals(2, roles.size());
    }

    @Test
    public void namesakeTieBreaksOnTheLowerIdSoResultsAreStable() {
        NameIndex index = new NameIndex();
        index.put("nm2", "Chris Miller", 10);
        index.put("nm1", "Chris Miller", 10);
        assertEquals(Set.of("nm1"), RoleClassifier.classify(index.match("Chris Miller Directs"), Set.of(), index).keySet());
    }

    @Test
    public void storedValuesAreLowerCase() {
        assertEquals("subject", Role.SUBJECT.value());
        assertEquals("mentioned", Role.MENTIONED.value());
    }
}
