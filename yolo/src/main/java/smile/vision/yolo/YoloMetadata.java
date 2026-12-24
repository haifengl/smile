/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE YOLO is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE YOLO is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE YOLO. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.vision.yolo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The description stored in a model file. Keys are read with or without the
 * {@code yolo.} prefix.
 *
 * @param task the task.
 * @param inputHeight the height of the network input.
 * @param inputWidth the width of the network input.
 * @param names the class names by class id; empty if the file has none.
 * @param end2end whether the heads predict non-overlapping objects, so that no
 *                non-maximum suppression is needed.
 * @param numKeypoints the number of keypoints of a pose model, otherwise 0.
 * @param keypointDims 2 for (x, y) or 3 for (x, y, visibility), otherwise 0.
 * @param depthSpace the meaning of the values of a depth model.
 */
public record YoloMetadata(YoloTask task, int inputHeight, int inputWidth, List<String> names,
                           boolean end2end, int numKeypoints, int keypointDims,
                           smile.vision.yolo.result.DepthSpace depthSpace) {
    private static final Pattern NAME = Pattern.compile(
            "[\"']?(\\d+)[\"']?\\s*:\\s*(?:'((?:\\\\.|[^'\\\\])*)'|\"((?:\\\\.|[^\"\\\\])*)\")");
    private static final Pattern INTEGER = Pattern.compile("\\d+");

    /** Copies the names. */
    public YoloMetadata {
        names = List.copyOf(names);
    }

    /**
     * Returns the name of a class, or its id if the model has no names.
     * @param classId the class id.
     * @return the name.
     */
    public String label(int classId) {
        return classId >= 0 && classId < names.size() ? names.get(classId) : Integer.toString(classId);
    }

    /**
     * Parses the metadata of a model.
     *
     * @param map the key-value pairs of the model file.
     * @param config the options, which override the file.
     * @param inputShape the declared NCHW input shape, with -1 for dynamic sizes, or null.
     * @return the metadata.
     */
    public static YoloMetadata parse(Map<String, String> map, YoloConfig config, long[] inputShape) {
        YoloTask task = config.task();
        if (task == null) {
            String value = get(map, "task");
            if (value == null) {
                throw new IllegalArgumentException("The model does not name its task; set YoloConfig.task()");
            }
            task = YoloTask.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        }

        int[] size = config.inputSize();
        if (size == null) {
            List<Integer> values = integers(map.containsKey("yolo.input_size") ? map.get("yolo.input_size") : map.get("imgsz"));
            if (!values.isEmpty()) {
                size = new int[] {values.getFirst(), values.getLast()};
            } else if (inputShape != null && inputShape.length == 4 && inputShape[2] > 0 && inputShape[3] > 0) {
                size = new int[] {(int) inputShape[2], (int) inputShape[3]};
            } else {
                int side = task == YoloTask.CLASSIFY ? 224 : 640;
                size = new int[] {side, side};
            }
        }

        var byId = new TreeMap<Integer, String>();
        String json = get(map, "names");
        if (json != null) {
            Matcher m = NAME.matcher(json);
            while (m.find()) {
                String name = m.group(2) != null ? m.group(2) : m.group(3);
                byId.put(Integer.parseInt(m.group(1)), name.replaceAll("\\\\(.)", "$1"));
            }
        }
        var names = new ArrayList<String>();
        if (!byId.isEmpty()) {
            for (int i = 0; i <= byId.lastKey(); i++) names.add(byId.getOrDefault(i, Integer.toString(i)));
        }

        String end2end = get(map, "end2end");
        boolean boxTask = task == YoloTask.DETECT || task == YoloTask.SEGMENT
                || task == YoloTask.POSE || task == YoloTask.OBB;
        List<Integer> kpt = integers(get(map, "kpt_shape"));
        if (task == YoloTask.POSE && kpt.size() != 2) {
            kpt = List.of(17, 3);
        }
        String space = get(map, "depth_space");
        return new YoloMetadata(task, size[0], size[1], names,
                end2end == null ? boxTask : Boolean.parseBoolean(end2end.trim().toLowerCase(java.util.Locale.ROOT)),
                task == YoloTask.POSE ? kpt.get(0) : 0,
                task == YoloTask.POSE ? kpt.get(1) : 0,
                space == null ? smile.vision.yolo.result.DepthSpace.LINEAR
                        : smile.vision.yolo.result.DepthSpace.valueOf(space.trim().toUpperCase(java.util.Locale.ROOT)));
    }

    private static String get(Map<String, String> map, String key) {
        String value = map.get("yolo." + key);
        return value != null ? value : map.get(key);
    }

    private static List<Integer> integers(String value) {
        var list = new ArrayList<Integer>();
        if (value != null) {
            Matcher m = INTEGER.matcher(value);
            while (m.find()) list.add(Integer.parseInt(m.group()));
        }
        return list;
    }
}
