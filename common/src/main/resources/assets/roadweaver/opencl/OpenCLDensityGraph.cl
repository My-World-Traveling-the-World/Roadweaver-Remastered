/* 文件职责：按照Java端编译的节点顺序计算粗采密度图。 */
#define NODE_CONSTANT 0
#define NODE_ADD 1
#define NODE_MUL 2
#define NODE_MIN 3
#define NODE_MAX 4
#define NODE_CLAMP 5
#define NODE_ABS 6
#define NODE_SQUARE 7
#define NODE_CUBE 8
#define NODE_HALF_NEGATIVE 9
#define NODE_QUARTER_NEGATIVE 10
#define NODE_SQUEEZE 11
#define NODE_INVERT 12
#define NODE_Y_CLAMPED_GRADIENT 13
#define NODE_RANGE_CHOICE 14
#define NODE_NOISE 15
#define NODE_SHIFTED_NOISE 16
#define NODE_SHIFT_A 17
#define NODE_SHIFT_B 18
#define NODE_SHIFT 19
#define NODE_SPLINE 20
#define NODE_WEIRD_SCALED_SAMPLER 21
#define NODE_CLAMP_TO_NEAREST_UNIT 22
#define NODE_MARKER 23
#define NODE_INTERPOLATED 24
#define NODE_BLENDED_NOISE 25
#define NODE_END_ISLAND 26
#define NODE_AXIS 27
#define NODE_MIX 28
#define NODE_RANGE_CHOICE_INCLUSIVE 29
#define NODE_SIN 30
#define NODE_COS 31
#define NODE_FLOOR 32
#define NODE_CEIL 33
#define NODE_SQRT_SIGNED 34
#define NODE_CELLULAR_FAST_NOISE 35
#define NODE_TECTONIC_CONFIG_NOISE 36

#define PARAM_SAMPLE_COUNT 0
#define PARAM_MIN_Y 1
#define PARAM_MAX_Y 2
#define PARAM_CELL_HEIGHT 3
#define PARAM_MIN_X 4
#define PARAM_MIN_Z 5
#define PARAM_STEP 6
#define PARAM_SAMPLE_WIDTH 7
#define PARAM_ROOT_NODE 8
#define PARAM_NODE_COUNT 9

static double read_value(__global double* scratch, int base, int node) {
    return node < 0 ? 0.0 : scratch[base + node];
}

static double spaghetti_rarity_3d(double value) {
    if (value < -0.5) {
        return 0.75;
    }
    if (value < 0.0) {
        return 1.0;
    }
    return value < 0.5 ? 1.5 : 2.0;
}

static double spaghetti_rarity_2d(double value) {
    if (value < -0.75) {
        return 0.5;
    }
    if (value < -0.5) {
        return 0.75;
    }
    if (value < 0.5) {
        return 1.0;
    }
    return value < 0.75 ? 2.0 : 3.0;
}

static double weird_scaled_rarity(int mapper_type, double value) {
    return mapper_type == 2 ? spaghetti_rarity_2d(value) : spaghetti_rarity_3d(value);
}

static double clamp_to_nearest_unit(double value, int resolution) {
    int scaled = (int)(value * (double)resolution);
    float clamped = (float)(scaled + 1);
    return (double)(clamped / (float)resolution);
}

static double spline_value(__global const int* spline_ints,
                           __global const double* spline_locations,
                           __global const int* spline_value_nodes,
                           __global const double* spline_derivatives,
                           __global double* scratch,
                           int scratch_base,
                           int spline_index) {
    int int_base = spline_index * 3;
    int coordinate_node = spline_ints[int_base];
    int point_offset = spline_ints[int_base + 1];
    int point_count = spline_ints[int_base + 2];
    float coordinate = (float)read_value(scratch, scratch_base, coordinate_node);
    int last = point_count - 1;

    if (coordinate < (float)spline_locations[point_offset]) {
        float derivative = (float)spline_derivatives[point_offset];
        float value = (float)read_value(scratch, scratch_base, spline_value_nodes[point_offset]);
        float location = (float)spline_locations[point_offset];
        return (double)(derivative == 0.0f ? value : value + derivative * (coordinate - location));
    }

    if (coordinate >= (float)spline_locations[point_offset + last]) {
        float derivative = (float)spline_derivatives[point_offset + last];
        float value = (float)read_value(scratch, scratch_base, spline_value_nodes[point_offset + last]);
        float location = (float)spline_locations[point_offset + last];
        return (double)(derivative == 0.0f ? value : value + derivative * (coordinate - location));
    }

    int interval = 0;
    for (int i = 0; i < last; i++) {
        float next_location = (float)spline_locations[point_offset + i + 1];
        if (coordinate < next_location) {
            interval = i;
            break;
        }
    }

    float location0 = (float)spline_locations[point_offset + interval];
    float location1 = (float)spline_locations[point_offset + interval + 1];
    float delta = (coordinate - location0) / (location1 - location0);
    float value0 = (float)read_value(scratch, scratch_base, spline_value_nodes[point_offset + interval]);
    float value1 = (float)read_value(scratch, scratch_base, spline_value_nodes[point_offset + interval + 1]);
    float derivative0 = (float)spline_derivatives[point_offset + interval];
    float derivative1 = (float)spline_derivatives[point_offset + interval + 1];
    float distance = location1 - location0;
    float f8 = derivative0 * distance - (value1 - value0);
    float f9 = -derivative1 * distance + (value1 - value0);
    float result = value0 + delta * (value1 - value0) + delta * (1.0f - delta) * (f8 + delta * (f9 - f8));
    return (double)result;
}

static double evaluate_node(__global const int* node_ints,
                            __global const double* node_values,
                            __global const int* normal_ints,
                            __global const double* normal_values,
                            __global const int* perlin_ints,
                            __global const double* perlin_values,
                            __global const double* amplitudes,
                            __global const int* improved_indices,
                            __global const double* improved_values,
                            __global const int* permutations,
                            __global const int* spline_ints,
                            __global const double* spline_locations,
                            __global const int* spline_value_nodes,
                            __global const double* spline_derivatives,
                            __global double* scratch,
                            int scratch_base,
                            int node,
                            int x,
                            int y,
                            int z) {
    int int_base = node * 5;
    int type = node_ints[int_base];
    int left = node_ints[int_base + 1];
    int right = node_ints[int_base + 2];
    int extra_a = node_ints[int_base + 3];
    int extra_b = node_ints[int_base + 4];
    int value_base = node * 4;
    double value_a = node_values[value_base];
    double value_b = node_values[value_base + 1];
    double lhs = type == NODE_BLENDED_NOISE ? 0.0 : read_value(scratch, scratch_base, left);
    double rhs = type == NODE_BLENDED_NOISE ? 0.0 : read_value(scratch, scratch_base, right);

    switch (type) {
        case NODE_CONSTANT:
            return value_a;
        case NODE_ADD:
            return lhs + rhs;
        case NODE_MUL:
            return lhs == 0.0 ? 0.0 : lhs * rhs;
        case NODE_MIN:
            return fmin(lhs, rhs);
        case NODE_MAX:
            return fmax(lhs, rhs);
        case NODE_CLAMP:
            return clamp_double(lhs, value_a, value_b);
        case NODE_ABS:
            return fabs(lhs);
        case NODE_SQUARE:
            return lhs * lhs;
        case NODE_CUBE:
            return lhs * lhs * lhs;
        case NODE_HALF_NEGATIVE:
            return lhs > 0.0 ? lhs : lhs * 0.5;
        case NODE_QUARTER_NEGATIVE:
            return lhs > 0.0 ? lhs : lhs * 0.25;
        case NODE_SQUEEZE: {
            double clamped = clamp_double(lhs, -1.0, 1.0);
            return clamped / 2.0 - clamped * clamped * clamped / 24.0;
        }
        case NODE_INVERT:
            return 1.0 / lhs;
        case NODE_Y_CLAMPED_GRADIENT:
            return clamped_map((double)y, (double)extra_a, (double)extra_b, value_a, value_b);
        case NODE_RANGE_CHOICE:
            return lhs >= value_a && lhs < value_b ? rhs : read_value(scratch, scratch_base, extra_a);
        case NODE_NOISE:
            return normal_noise(normal_ints, normal_values, perlin_ints, perlin_values, amplitudes, improved_indices,
                    improved_values, permutations, extra_a, (double)x * value_a, (double)y * value_b, (double)z * value_a);
        case NODE_SHIFTED_NOISE:
            return normal_noise(normal_ints, normal_values, perlin_ints, perlin_values, amplitudes, improved_indices,
                    improved_values, permutations, extra_b,
                    (double)x * value_a + lhs,
                    (double)y * value_b + rhs,
                    (double)z * value_a + read_value(scratch, scratch_base, extra_a));
        case NODE_SHIFT_A:
            return normal_noise(normal_ints, normal_values, perlin_ints, perlin_values, amplitudes, improved_indices,
                    improved_values, permutations, extra_a, (double)x * 0.25, 0.0, (double)z * 0.25) * 4.0;
        case NODE_SHIFT_B:
            return normal_noise(normal_ints, normal_values, perlin_ints, perlin_values, amplitudes, improved_indices,
                    improved_values, permutations, extra_a, (double)z * 0.25, (double)x * 0.25, 0.0) * 4.0;
        case NODE_SHIFT:
            return normal_noise(normal_ints, normal_values, perlin_ints, perlin_values, amplitudes, improved_indices,
                    improved_values, permutations, extra_a, (double)x * 0.25, (double)y * 0.25, (double)z * 0.25) * 4.0;
        case NODE_SPLINE:
            return spline_value(spline_ints, spline_locations, spline_value_nodes, spline_derivatives, scratch, scratch_base, extra_a);
        case NODE_WEIRD_SCALED_SAMPLER: {
            double rarity = weird_scaled_rarity(extra_b, lhs);
            return rarity * fabs(normal_noise(normal_ints, normal_values, perlin_ints, perlin_values, amplitudes, improved_indices,
                    improved_values, permutations, extra_a, (double)x / rarity, (double)y / rarity, (double)z / rarity));
        }
        case NODE_CLAMP_TO_NEAREST_UNIT:
            return clamp_to_nearest_unit(lhs, extra_a);
        case NODE_BLENDED_NOISE:
            return blended_noise(
                    perlin_ints,
                    improved_indices,
                    improved_values,
                    permutations,
                    left,
                    right,
                    extra_a,
                    value_a,
                    value_b,
                    node_values[value_base + 2],
                    node_values[value_base + 3],
                    read_value(scratch, scratch_base, extra_b),
                    x,
                    y,
                    z);
        case NODE_END_ISLAND:
            return end_island_density(permutations, extra_a, x, z);
        case NODE_AXIS:
            return extra_a == 0 ? (double)x : (extra_a == 1 ? (double)y : (double)z);
        case NODE_MIX:
            if (lhs <= 0.0) return rhs;
            if (lhs >= 1.0) return read_value(scratch, scratch_base, extra_a);
            return rhs * (1.0 - lhs) + read_value(scratch, scratch_base, extra_a) * lhs;
        case NODE_RANGE_CHOICE_INCLUSIVE:
            return lhs >= value_a && lhs <= value_b
                    ? rhs : read_value(scratch, scratch_base, extra_a);
        case NODE_SIN:
            return sin(lhs);
        case NODE_COS:
            return cos(lhs);
        case NODE_FLOOR:
            return floor(lhs);
        case NODE_CEIL:
            return ceil(lhs);
        case NODE_SQRT_SIGNED:
            return lhs == 0.0 ? 0.0 : (lhs > 0.0 ? sqrt(lhs) : -sqrt(-lhs));
        case NODE_CELLULAR_FAST_NOISE: {
            int parameter_base = extra_b * 4;
            int seed = (int)node_values[parameter_base];
            float frequency = (float)node_values[parameter_base + 1];
            float jitter = (float)node_values[parameter_base + 2];
            int return_type = (int)node_values[parameter_base + 3];
            return lithostitched_cellular_noise(
                    seed, frequency, jitter, return_type,
                    (double)x * value_a + lhs,
                    (double)y * value_b + rhs,
                    (double)z * value_a + read_value(scratch, scratch_base, extra_a));
        }
        case NODE_TECTONIC_CONFIG_NOISE: {
            double shifted_x = node_values[value_base + 3] != 0.0
                    ? ((double)x + lhs) * value_a : (double)x * value_a + lhs;
            double shift_z = read_value(scratch, scratch_base, extra_b);
            double shifted_z = node_values[value_base + 3] != 0.0
                    ? ((double)z + shift_z) * value_a : (double)z * value_a + shift_z;
            double sampled = normal_noise(
                    normal_ints, normal_values, perlin_ints, perlin_values, amplitudes,
                    improved_indices, improved_values, permutations, extra_a,
                    shifted_x, 0.0, shifted_z);
            return sampled * value_b + node_values[value_base + 2];
        }
        case NODE_MARKER:
        case NODE_INTERPOLATED:
            return lhs;
        default:
            return 0.0;
    }
}

static void evaluate_graph(__global const int* params,
                                 __global const int* node_ints,
                                 __global const double* node_values,
                                 __global const int* normal_ints,
                                 __global const double* normal_values,
                                 __global const int* perlin_ints,
                                 __global const double* perlin_values,
                                 __global const double* amplitudes,
                                 __global const int* improved_indices,
                                 __global const double* improved_values,
                                 __global const int* permutations,
                                 __global const int* spline_ints,
                                 __global const double* spline_locations,
                                 __global const int* spline_value_nodes,
                                 __global const double* spline_derivatives,
                                 __global double* scratch,
                                 int scratch_base,
                                 int x,
                                 int y,
                                 int z) {
    for (int node = 0; node < params[PARAM_NODE_COUNT]; node++) {
        scratch[scratch_base + node] = evaluate_node(
                node_ints, node_values, normal_ints, normal_values, perlin_ints, perlin_values,
                amplitudes, improved_indices, improved_values, permutations, spline_ints,
                spline_locations, spline_value_nodes, spline_derivatives, scratch, scratch_base,
                node, x, y, z);
    }
}
