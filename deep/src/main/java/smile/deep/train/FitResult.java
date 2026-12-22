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
package smile.deep.train;

import java.util.List;
import java.util.Map;

/**
 * The outcome of a training run. A resumed run only reports what happened
 * after it resumed.
 *
 * @param steps the number of optimizer steps, including those before a resume.
 * @param epochs the number of completed epochs.
 * @param losses the mean training loss of each logging interval.
 * @param evaluations the results of each evaluation on the validation data.
 * @param stoppedEarly true if a callback stopped the run.
 *
 * @author Haifeng Li
 */
public record FitResult(long steps, int epochs, List<Double> losses,
                        List<Map<String, Double>> evaluations, boolean stoppedEarly) { }
