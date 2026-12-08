/* 文件职责：粗采密度图共用的噪声、插值及Lithostitched兼容计算。 */
#pragma OPENCL EXTENSION cl_khr_fp64 : enable
#pragma OPENCL FP_CONTRACT OFF

/*__LITHOSTITCHED_FAST_NOISE_TABLE__*/

static __attribute__((const)) int lithostitched_fast_round(const double value) {
    return value >= 0.0 ? (int)(value + 0.5) : (int)(value - 0.5);
}

static __attribute__((const)) int lithostitched_cellular_hash(
        const int seed, const uint x, const uint y, const uint z) {
    uint hash = ((uint)seed) ^ x ^ y ^ z;
    hash *= 668265261u;
    return (int)hash;
}

static __attribute__((pure)) double lithostitched_cellular_noise(
        const int seed, const float frequency, const float cellular_jitter,
        const int return_type, const double raw_x, const double raw_y, const double raw_z) {
    const double scaled_x = raw_x * (double)frequency;
    const double scaled_y = raw_y * (double)frequency;
    const double scaled_z = raw_z * (double)frequency;
    const int xr = lithostitched_fast_round(scaled_x);
    const int yr = lithostitched_fast_round(scaled_y);
    const int zr = lithostitched_fast_round(scaled_z);
    const float jitter = 0x1.95a6a6p-2f * cellular_jitter;
    float closest_distance = 0x1.fffffep127f;
    float second_closest_distance = 0x1.fffffep127f;
    int closest_hash = 0;
    uint x_primed = ((uint)(xr - 1)) * 501125321u;
    for (int xi = xr - 1; xi <= xr + 1; xi++) {
        uint y_primed = ((uint)(yr - 1)) * 1136930381u;
        for (int yi = yr - 1; yi <= yr + 1; yi++) {
            uint z_primed = ((uint)(zr - 1)) * 1720413743u;
            for (int zi = zr - 1; zi <= zr + 1; zi++) {
                const int hash = lithostitched_cellular_hash(seed, x_primed, y_primed, z_primed);
                const uint vector_index = ((uint)hash) & 1020u;
                const float xd = (float)((double)xi - scaled_x)
                        + lithostitched_rand_vecs3d[vector_index] * jitter;
                const float yd = (float)((double)yi - scaled_y)
                        + lithostitched_rand_vecs3d[vector_index | 1u] * jitter;
                const float zd = (float)((double)zi - scaled_z)
                        + lithostitched_rand_vecs3d[vector_index | 2u] * jitter;
                const float distance = xd * xd + yd * yd + zd * zd;
                second_closest_distance = fmax(fmin(second_closest_distance, distance), closest_distance);
                if (distance < closest_distance) {
                    closest_distance = distance;
                    closest_hash = hash;
                }
                z_primed += 1720413743u;
            }
            y_primed += 1136930381u;
        }
        x_primed += 501125321u;
    }
    if (return_type == 0) return (double)((float)closest_hash * 0x1.0p-31f);
    const float distance = sqrt(closest_distance);
    if (return_type == 1) return (double)(distance - 1.0f);
    const float distance_2 = sqrt(second_closest_distance);
    if (return_type == 2) return (double)(distance_2 - 1.0f);
    if (return_type == 3) return (double)((distance_2 + distance) * 0.5f - 1.0f);
    if (return_type == 4) return (double)(distance_2 - distance - 1.0f);
    if (return_type == 5) return (double)(distance_2 * distance * 0.5f - 1.0f);
    if (return_type == 6) return (double)(distance / distance_2 - 1.0f);
    return 0.0;
}

static int floor_int(double value) {
    int i = (int)value;
    return value < (double)i ? i - 1 : i;
}

static double lerp(double delta, double start, double end) {
    return start + delta * (end - start);
}

static double lerp2(double dx, double dy, double v00, double v10, double v01, double v11) {
    return lerp(dy, lerp(dx, v00, v10), lerp(dx, v01, v11));
}

static double lerp3(double dx, double dy, double dz,
                    double v000, double v100, double v010, double v110,
                    double v001, double v101, double v011, double v111) {
    return lerp(dz, lerp2(dx, dy, v000, v100, v010, v110), lerp2(dx, dy, v001, v101, v011, v111));
}

static double smoothstep(double value) {
    return value * value * value * (value * (value * 6.0 - 15.0) + 10.0);
}

static double clamp_double(double value, double min_value, double max_value) {
    return value < min_value ? min_value : fmin(value, max_value);
}

static double clamped_lerp(double start, double end, double delta) {
    if (delta < 0.0) {
        return start;
    }
    if (delta > 1.0) {
        return end;
    }
    return lerp(delta, start, end);
}

static double clamped_map(double value, double old_min, double old_max, double new_min, double new_max) {
    return clamped_lerp(new_min, new_max, (value - old_min) / (old_max - old_min));
}

static double perlin_wrap(double value) {
    return value - floor(value / 33554432.0 + 0.5) * 33554432.0;
}

static int permutation(__global const int* permutations, int noise_index, int value) {
    return permutations[noise_index * 256 + (value & 255)] & 255;
}

static double grad_dot(int gradient, double x, double y, double z) {
    switch (gradient & 15) {
        case 0: return x + y;
        case 1: return -x + y;
        case 2: return x - y;
        case 3: return -x - y;
        case 4: return x + z;
        case 5: return -x + z;
        case 6: return x - z;
        case 7: return -x - z;
        case 8: return y + z;
        case 9: return -y + z;
        case 10: return y - z;
        case 11: return -y - z;
        case 12: return x + y;
        case 13: return -y + z;
        case 14: return -x + y;
        default: return -y - z;
    }
}

static double improved_noise(__global const double* improved_values,
                             __global const int* permutations,
                             int noise_index,
                             double x,
                             double y,
                             double z,
                             double y_scale,
                             double y_max) {
    double shifted_x = x + improved_values[noise_index * 3];
    double shifted_y = y + improved_values[noise_index * 3 + 1];
    double shifted_z = z + improved_values[noise_index * 3 + 2];
    int floor_x = floor_int(shifted_x);
    int floor_y = floor_int(shifted_y);
    int floor_z = floor_int(shifted_z);
    double local_x = shifted_x - (double)floor_x;
    double local_y = shifted_y - (double)floor_y;
    double local_z = shifted_z - (double)floor_z;
    double y_offset = 0.0;
    if (y_scale != 0.0) {
        double y_limit = y_max >= 0.0 && y_max < local_y ? y_max : local_y;
        y_offset = floor(y_limit / y_scale + (double)1.0e-7f) * y_scale;
    }

    int i = permutation(permutations, noise_index, floor_x);
    int j = permutation(permutations, noise_index, floor_x + 1);
    int k = permutation(permutations, noise_index, i + floor_y);
    int l = permutation(permutations, noise_index, i + floor_y + 1);
    int i1 = permutation(permutations, noise_index, j + floor_y);
    int j1 = permutation(permutations, noise_index, j + floor_y + 1);
    double y_sample = local_y - y_offset;

    double d0 = grad_dot(permutation(permutations, noise_index, k + floor_z), local_x, y_sample, local_z);
    double d1 = grad_dot(permutation(permutations, noise_index, i1 + floor_z), local_x - 1.0, y_sample, local_z);
    double d2 = grad_dot(permutation(permutations, noise_index, l + floor_z), local_x, y_sample - 1.0, local_z);
    double d3 = grad_dot(permutation(permutations, noise_index, j1 + floor_z), local_x - 1.0, y_sample - 1.0, local_z);
    double d4 = grad_dot(permutation(permutations, noise_index, k + floor_z + 1), local_x, y_sample, local_z - 1.0);
    double d5 = grad_dot(permutation(permutations, noise_index, i1 + floor_z + 1), local_x - 1.0, y_sample, local_z - 1.0);
    double d6 = grad_dot(permutation(permutations, noise_index, l + floor_z + 1), local_x, y_sample - 1.0, local_z - 1.0);
    double d7 = grad_dot(permutation(permutations, noise_index, j1 + floor_z + 1), local_x - 1.0, y_sample - 1.0, local_z - 1.0);

    return lerp3(smoothstep(local_x), smoothstep(local_y), smoothstep(local_z), d0, d1, d2, d3, d4, d5, d6, d7);
}

static double perlin_noise(__global const int* perlin_ints,
                           __global const double* perlin_values,
                           __global const double* amplitudes,
                           __global const int* improved_indices,
                           __global const double* improved_values,
                           __global const int* permutations,
                           int noise_index,
                           double x,
                           double y,
                           double z) {
    if (noise_index < 0) {
        return 0.0;
    }
    int int_base = noise_index * 4;
    int octave_count = perlin_ints[int_base + 1];
    int amplitude_offset = perlin_ints[int_base + 2];
    int improved_offset = perlin_ints[int_base + 3];
    int value_base = noise_index * 3;
    double input_factor = perlin_values[value_base];
    double value_factor = perlin_values[value_base + 1];
    double result = 0.0;

    for (int i = 0; i < octave_count; i++) {
        int improved_index = improved_indices[improved_offset + i];
        if (improved_index >= 0) {
            double noise = improved_noise(
                    improved_values,
                    permutations,
                    improved_index,
                    perlin_wrap(x * input_factor),
                    perlin_wrap(y * input_factor),
                    perlin_wrap(z * input_factor),
                    0.0,
                    0.0);
            result += amplitudes[amplitude_offset + i] * noise * value_factor;
        }
        input_factor *= 2.0;
        value_factor /= 2.0;
    }
    return result;
}

static double normal_noise(__global const int* normal_ints,
                           __global const double* normal_values,
                           __global const int* perlin_ints,
                           __global const double* perlin_values,
                           __global const double* amplitudes,
                           __global const int* improved_indices,
                           __global const double* improved_values,
                           __global const int* permutations,
                           int noise_index,
                           double x,
                           double y,
                           double z) {
    if (noise_index < 0) {
        return 0.0;
    }
    int int_base = noise_index * 2;
    int first = normal_ints[int_base];
    int second = normal_ints[int_base + 1];
    double value_factor = normal_values[noise_index * 2];
    double input_factor = 1.0181268882175227;
    return (perlin_noise(perlin_ints, perlin_values, amplitudes, improved_indices, improved_values, permutations, first, x, y, z)
            + perlin_noise(perlin_ints, perlin_values, amplitudes, improved_indices, improved_values, permutations, second, x * input_factor, y * input_factor, z * input_factor)) * value_factor;
}

static int perlin_octave_noise(__global const int* perlin_ints,
                               __global const int* improved_indices,
                               int perlin_index,
                               int octave) {
    if (perlin_index < 0) {
        return -1;
    }
    int int_base = perlin_index * 4;
    int octave_count = perlin_ints[int_base + 1];
    if (octave < 0 || octave >= octave_count) {
        return -1;
    }
    return improved_indices[perlin_ints[int_base + 3] + (octave_count - 1 - octave)];
}

static double blended_noise(__global const int* perlin_ints,
                            __global const int* improved_indices,
                            __global const double* improved_values,
                            __global const int* permutations,
                            int min_limit_noise,
                            int max_limit_noise,
                            int main_noise,
                            double xz_multiplier,
                            double y_multiplier,
                            double xz_factor,
                            double y_factor,
                            double smear_scale_multiplier,
                            int x,
                            int y,
                            int z) {
    double scaled_x = (double)x * xz_multiplier;
    double scaled_y = (double)y * y_multiplier;
    double scaled_z = (double)z * xz_multiplier;
    double main_x = scaled_x / xz_factor;
    double main_y = scaled_y / y_factor;
    double main_z = scaled_z / xz_factor;
    double smear = y_multiplier * smear_scale_multiplier;
    double main_smear = smear / y_factor;
    double min_value = 0.0;
    double max_value = 0.0;
    double main_value = 0.0;
    double octave_scale = 1.0;

    for (int octave = 0; octave < 8; octave++) {
        int noise_index = perlin_octave_noise(perlin_ints, improved_indices, main_noise, octave);
        if (noise_index >= 0) {
            main_value += improved_noise(
                    improved_values,
                    permutations,
                    noise_index,
                    perlin_wrap(main_x * octave_scale),
                    perlin_wrap(main_y * octave_scale),
                    perlin_wrap(main_z * octave_scale),
                    main_smear * octave_scale,
                    main_y * octave_scale) / octave_scale;
        }
        octave_scale /= 2.0;
    }

    double blend = (main_value / 10.0 + 1.0) / 2.0;
    int skip_min = blend >= 1.0;
    int skip_max = blend <= 0.0;
    octave_scale = 1.0;
    for (int octave = 0; octave < 16; octave++) {
        double sample_x = perlin_wrap(scaled_x * octave_scale);
        double sample_y = perlin_wrap(scaled_y * octave_scale);
        double sample_z = perlin_wrap(scaled_z * octave_scale);
        double y_scale = smear * octave_scale;
        if (!skip_min) {
            int noise_index = perlin_octave_noise(perlin_ints, improved_indices, min_limit_noise, octave);
            if (noise_index >= 0) {
                min_value += improved_noise(
                        improved_values, permutations, noise_index,
                        sample_x, sample_y, sample_z, y_scale, scaled_y * octave_scale) / octave_scale;
            }
        }
        if (!skip_max) {
            int noise_index = perlin_octave_noise(perlin_ints, improved_indices, max_limit_noise, octave);
            if (noise_index >= 0) {
                max_value += improved_noise(
                        improved_values, permutations, noise_index,
                        sample_x, sample_y, sample_z, y_scale, scaled_y * octave_scale) / octave_scale;
            }
        }
        octave_scale /= 2.0;
    }
    return clamped_lerp(min_value / 512.0, max_value / 512.0, blend) / 128.0;
}

static double simplex_corner_2d(int gradient, double x, double y) {
    double attenuation = 0.5 - x * x - y * y;
    if (attenuation < 0.0) {
        return 0.0;
    }
    attenuation *= attenuation;
    return attenuation * attenuation * grad_dot(gradient, x, y, 0.0);
}

static double simplex_noise_2d(__global const int* permutations,
                               int noise_index,
                               double x,
                               double y) {
    const double f2 = 0.3660254037844386;
    const double g2 = 0.21132486540518713;
    double skew = (x + y) * f2;
    int cell_x = floor_int(x + skew);
    int cell_y = floor_int(y + skew);
    double unskew = (double)(cell_x + cell_y) * g2;
    double local_x = x - ((double)cell_x - unskew);
    double local_y = y - ((double)cell_y - unskew);
    int offset_x = local_x > local_y ? 1 : 0;
    int offset_y = local_x > local_y ? 0 : 1;
    double middle_x = local_x - (double)offset_x + g2;
    double middle_y = local_y - (double)offset_y + g2;
    double last_x = local_x - 1.0 + 2.0 * g2;
    double last_y = local_y - 1.0 + 2.0 * g2;
    int first = permutation(permutations, noise_index,
            cell_x + permutation(permutations, noise_index, cell_y)) % 12;
    int middle = permutation(permutations, noise_index,
            cell_x + offset_x + permutation(permutations, noise_index, cell_y + offset_y)) % 12;
    int last = permutation(permutations, noise_index,
            cell_x + 1 + permutation(permutations, noise_index, cell_y + 1)) % 12;
    return 70.0 * (
            simplex_corner_2d(first, local_x, local_y)
            + simplex_corner_2d(middle, middle_x, middle_y)
            + simplex_corner_2d(last, last_x, last_y));
}

static double end_island_density(__global const int* permutations,
                                 int noise_index,
                                 int block_x,
                                 int block_z) {
    int island_x = (block_x / 8);
    int island_z = (block_z / 8);
    int half_x = island_x / 2;
    int half_z = island_z / 2;
    int remainder_x = island_x % 2;
    int remainder_z = island_z % 2;
    int radial_bits = as_int((uint)island_x * (uint)island_x + (uint)island_z * (uint)island_z);
    float height = 100.0f - sqrt((float)radial_bits) * 8.0f;
    height = clamp(height, -100.0f, 80.0f);

    for (int offset_x = -12; offset_x <= 12; offset_x++) {
        for (int offset_z = -12; offset_z <= 12; offset_z++) {
            long sample_x = (long)(half_x + offset_x);
            long sample_z = (long)(half_z + offset_z);
            if (sample_x * sample_x + sample_z * sample_z > 4096L
                    && simplex_noise_2d(permutations, noise_index, (double)sample_x, (double)sample_z) < -0.9f) {
                float scale = fmod(fabs((float)sample_x) * 3439.0f + fabs((float)sample_z) * 147.0f, 13.0f) + 9.0f;
                float local_x = (float)(remainder_x - offset_x * 2);
                float local_z = (float)(remainder_z - offset_z * 2);
                float candidate = 100.0f - sqrt(local_x * local_x + local_z * local_z) * scale;
                candidate = clamp(candidate, -100.0f, 80.0f);
                height = fmax(height, candidate);
            }
        }
    }
    return ((double)height - 8.0) / 128.0;
}
