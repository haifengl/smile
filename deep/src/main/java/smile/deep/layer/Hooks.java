/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.layer;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import smile.deep.tensor.Tensor;

/**
 * The hooks of one layer. They run in registration order.
 *
 * @author Haifeng Li
 */
public final class Hooks {
    private final List<ForwardPreHook> pre = new CopyOnWriteArrayList<>();
    private final List<ForwardHook> post = new CopyOnWriteArrayList<>();

    private final List<BackwardHook> backward = new CopyOnWriteArrayList<>();

    /** Constructor. */
    public Hooks() {
    }

    HookHandle addPre(ForwardPreHook hook) {
        return add(pre, hook);
    }

    HookHandle addPost(ForwardHook hook) {
        return add(post, hook);
    }

    HookHandle addBackward(BackwardHook hook) {
        return add(backward, hook);
    }

    /** Each registration has its own entry, so that one handle removes exactly its registration. */
    private static <T> HookHandle add(List<T> list, T hook) {
        Objects.requireNonNull(hook, "hook");
        list.add(hook);
        boolean[] removed = {false};
        return () -> {
            if (!removed[0]) {
                removed[0] = true;
                list.remove(hook);
            }
        };
    }

    boolean isEmpty() {
        return pre.isEmpty() && post.isEmpty() && backward.isEmpty();
    }

    Tensor run(Layer layer, Tensor input) {
        for (var hook : pre) {
            Tensor replaced = hook.apply(layer, input);
            if (replaced != null) input = replaced;
        }
        Tensor output = backward.isEmpty() ? layer.forward(input)
                : BackwardProbe.forward(layer, input, backward);
        for (var hook : post) {
            Tensor replaced = hook.apply(layer, input, output);
            if (replaced != null) output = replaced;
        }
        return output;
    }
}
