/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.decision;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class QuestionTest {
    @Test
    public void testQuestionsOfARequest() {
        Question noul = Question.of("n", Map.of("type", "noul", "instructions", "ok?",
                "criteria", Map.of("true", "It is.")));
        assertEquals(List.of("false", "true"), noul.options());
        assertEquals(List.of("No, the condition does not hold.", "It is."), noul.descriptions());

        Question score = Question.of("s", Map.of("type", "score", "criteria", List.of("low", "high")));
        assertEquals(List.of("0", "1"), score.options());
        assertNull(score.instructions());

        for (Object bad : List.of("noul", Map.of("type", "box"), Map.of("type", "choice"),
                Map.of("type", "choice", "criteria", Map.of()), Map.of("type", "score", "criteria", List.of("one")),
                Map.of("type", "noul", "criteria", Map.of("maybe", "x")), Map.of("type", "noul", "extra", 1))) {
            assertThrows(IllegalArgumentException.class, () -> Question.of("q", bad), bad.toString());
        }
    }

    @Test
    public void testConfidenceFollowsSystemOne() {
        Map<String, Object> criteria = new LinkedHashMap<>();
        criteria.put("a", null);
        criteria.put("b", null);
        var choice = (Answer.Choice) Answer.of(Question.choice("c", null, criteria), new double[] {0.2, 0.8});
        assertEquals("b", choice.choice());
        assertEquals(0.6, choice.confidence(), 1e-12);

        var noul = (Answer.Noul) Answer.of(Question.noul("n", null, null), new double[] {0.3, 0.7});
        assertEquals(0.7, noul.noul(), 1e-12);

        // Levels 0, 1, 2 with the mass at 2: distance 0.2*1 + 0.1*2 = 0.4, uniform distance 2/3.
        var score = (Answer.Score) Answer.of(Question.score("s", null, List.of("x", "y", "z")),
                new double[] {0.1, 0.2, 0.7});
        assertEquals(1.6, score.score(), 1e-12);
        assertEquals(1 - 0.4 / (2.0 / 3), score.confidence(), 1e-12);
        assertEquals("z", score.legend().get("2"));
    }
}
