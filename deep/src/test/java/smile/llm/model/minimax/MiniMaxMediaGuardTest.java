/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.minimax;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/**
 * An uploaded "video" must not make ffmpeg read other files. Needs ffmpeg with the DASH demuxer on the PATH.
 *
 * @author Haifeng Li
 */
public class MiniMaxMediaGuardTest {
    private static boolean ffmpeg(String... args) {
        try {
            return new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start().waitFor() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private static String dataUrl(byte[] bytes) {
        return "data:video/mp4;base64," + Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    public void testGivenManifestNamingAnotherFileWhenReadAsVideoThenRefused() throws Exception {
        Path other = Files.createTempFile("smile-other-", ".mp4");
        try {
            assumeTrue(ffmpeg("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "color=red:size=64x64:duration=1:rate=5",
                    "-movflags", "frag_keyframe+empty_moov+default_base_moof", other.toString()), "no ffmpeg");
            // the file itself is a video
            assertFalse(MiniMaxMedia.video(dataUrl(Files.readAllBytes(other)), null).frames().isEmpty());

            String manifest = "<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" "
                    + "mediaPresentationDuration=\"PT1S\" minBufferTime=\"PT1S\" "
                    + "profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\"><Period><AdaptationSet mimeType=\"video/mp4\">"
                    + "<Representation id=\"v\" bandwidth=\"1000\" width=\"64\" height=\"64\"><BaseURL>" + other.toUri()
                    + "</BaseURL></Representation></AdaptationSet></Period></MPD>";
            assertThrows(IOException.class,
                    () -> MiniMaxMedia.video(dataUrl(manifest.getBytes(StandardCharsets.UTF_8)), null));
        } finally {
            Files.deleteIfExists(other);
        }
    }
}
