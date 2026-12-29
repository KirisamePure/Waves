uniform sampler2D waves_surface_mask;
uniform float waves_surface_replace;
uniform float waves_surface_origin_x;
uniform float waves_surface_origin_z;
float waves_cell_covered(vec2 p) {
    vec2 local = p - vec2(waves_surface_origin_x, waves_surface_origin_z);
    if (local.x < 0.003 || local.y < 0.003 || local.x > 159.997 || local.y > 159.997) return 0.0;
    // Include either neighboring cell at an exact voxel face, so old vertical side walls disappear too.
    vec2 uv = local / 160.0;
    vec2 e = vec2(0.002 / 160.0);
    return max(max(texture2D(waves_surface_mask, uv - e).r, texture2D(waves_surface_mask, uv + e).r),
               max(texture2D(waves_surface_mask, uv + vec2(e.x, -e.y)).r,
                   texture2D(waves_surface_mask, uv + vec2(-e.x, e.y)).r));
}
// Thin water of the run-up sheet: film thickness and world position. The edge breaks up like a draining film.
float waves_film_hash(vec2 p) { return fract(sin(dot(mod(p, 256.0), vec2(127.1, 311.7))) * 43758.5453); }
bool waves_film_gap(vec3 film) {
    vec2 p = film.yz * 4.0, i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float noise = mix(mix(waves_film_hash(i), waves_film_hash(i + vec2(1, 0)), f.x),
                      mix(waves_film_hash(i + vec2(0, 1)), waves_film_hash(i + vec2(1, 1)), f.x), f.y);
    return film.x < 0.04 + 0.7 * noise;
}
