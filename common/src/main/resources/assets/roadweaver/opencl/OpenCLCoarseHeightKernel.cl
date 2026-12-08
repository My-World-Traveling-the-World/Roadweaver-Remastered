/* 文件职责：沿CPU粗采网格二分查找初始密度表面，输出每列高度。 */
static int align_to_cpu_grid(int value) {
    int quotient = value / 4;
    if (value < 0 && value % 4 != 0) {
        quotient -= 1;
    }
    return quotient * 4;
}

__kernel void roadweaver_coarse_height_sample(
        __global const int* params,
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
        __global int* heights
) {
    int index = get_global_id(0);
    int sample_count = params[PARAM_SAMPLE_COUNT];
    if (index >= sample_count) {
        return;
    }

    int sample_width = params[PARAM_SAMPLE_WIDTH];
    int sample_x = index % sample_width;
    int sample_z = index / sample_width;
    int x = align_to_cpu_grid(params[PARAM_MIN_X] + sample_x * params[PARAM_STEP]);
    int z = align_to_cpu_grid(params[PARAM_MIN_Z] + sample_z * params[PARAM_STEP]);
    int min_y = params[PARAM_MIN_Y];
    int max_y = params[PARAM_MAX_Y];
    int cell_height = params[PARAM_CELL_HEIGHT];
    int node_count = params[PARAM_NODE_COUNT];
    int root_node = params[PARAM_ROOT_NODE];
    int scratch_base = index * node_count;

    int result = min_y;
    // 按地形初始密度的单调性二分表面单元，保持逐层扫描结果并减少密度图求值。

    int steps = (max_y - min_y) / cell_height;
    int lo = 0;
    int hi = steps;
    while (lo < hi) {
        int mid = (lo + hi) >> 1;
        int y = max_y - mid * cell_height;
        evaluate_graph(params, node_ints, node_values, normal_ints, normal_values, perlin_ints, perlin_values,
                amplitudes, improved_indices, improved_values, permutations, spline_ints, spline_locations,
                spline_value_nodes, spline_derivatives, scratch, scratch_base, x, y, z);
        if (scratch[scratch_base + root_node] > 0.390625) {
            hi = mid;
        } else {
            lo = mid + 1;
        }
    }
    {
        int y = max_y - lo * cell_height;
        evaluate_graph(params, node_ints, node_values, normal_ints, normal_values, perlin_ints, perlin_values,
                amplitudes, improved_indices, improved_values, permutations, spline_ints, spline_locations,
                spline_value_nodes, spline_derivatives, scratch, scratch_base, x, y, z);
        if (scratch[scratch_base + root_node] > 0.390625) {
            result = y;
        }
    }
    heights[index] = result;
}
