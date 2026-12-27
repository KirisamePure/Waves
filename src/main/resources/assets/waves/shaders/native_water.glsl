// Built into the Mod's native terrain renderer; not an Iris shader pack.
in vec3 waves_source;
in vec3 waves_surface;
in vec3 waves_surface_normal;
in vec3 waves_light;
flat in float waves_is_water;
uniform float waves_is_native;
uniform float waves_amplitude;
uniform float waves_camera_y;
uniform float waves_sea_level;
uniform float waves_sea_only;
uniform float waves_foam;
uniform float waves_time;
uniform float waves_noise_x;
uniform float waves_noise_z;
uniform sampler2D waves_shore_field;
uniform float waves_shore_enabled;
uniform float waves_field_origin_x;
uniform float waves_field_origin_z;
uniform vec4 waves_foam_rect;
// World-anchored froth from the block atlas, the same pattern the shoreline sheet uses. Its value is rank
// normalized: comparing it with 1 - cover shows exactly that fraction of the surface as foam.
float waves_froth(vec2 world) {
    vec2 p = world / 4.0;
    return textureGrad(u_BlockTex, waves_foam_rect.xy + fract(p) * waves_foam_rect.zw,
        dFdx(p) * waves_foam_rect.zw, dFdy(p) * waves_foam_rect.zw).r;
}
// Must match RunupSurface.surf.
float waves_surf(float d, float crest) {
    return exp(-d * 0.55) * (0.18 + 0.8 * smoothstep(-0.15, 0.6, crest));
}
vec4 waves_shade(vec4 color) {
    if (waves_is_native < 0.5 || waves_is_water < 0.5 || waves_amplitude <= 0.0) return color;
    if (waves_sea_only > 0.5 && abs(waves_surface.y + waves_camera_y - waves_sea_level) > waves_amplitude * 1.6 + 1.25) return color;
    vec3 n = normalize(waves_surface_normal);
    vec3 eye = normalize(-waves_surface);
    float fresnel = pow(1.0 - max(dot(n, eye), 0.0), 4.0);
    float slopeLight = clamp(dot(n, normalize(vec3(0.3, 1, 0.4))), 0.3, 1.0);
    color.rgb *= 0.7 + 0.4 * slopeLight;
    color.rgb = mix(color.rgb, u_FogColor.rgb, fresnel * 0.3);
    color.a = min(0.95, color.a + fresnel * 0.2);
    vec2 world = waves_surface.xz + vec2(waves_noise_x, waves_noise_z);
    float froth = waves_froth(world);
    float crest = (waves_surface.y + waves_camera_y - (waves_sea_level - 0.111111)) / max(0.1, waves_amplitude);
    // Whitecaps: streaks on the highest crests only, denser in a storm.
    float cover = 0.55 * smoothstep(0.42, 1.05, crest) * smoothstep(0.4, 1.4, waves_amplitude);
    if (waves_shore_enabled > 0.5) {
        vec2 local = waves_surface.xz - vec2(waves_field_origin_x, waves_field_origin_z);
        float edge = min(min(local.x, local.y), min(128.0 - local.x, 128.0 - local.y));
        if (edge > 0.0) {
            float d = max(0.0, texture(waves_shore_field, local / 128.0).r - 0.5);
            cover = max(cover, waves_surf(d, crest) * smoothstep(1.0, 8.0, edge) * smoothstep(0.2, 1.3, waves_amplitude));
        }
    }
    cover = clamp(cover * waves_foam, 0.0, 0.95);
    float foam = 0.9 * smoothstep(1.0 - cover, 1.12 - cover, froth) * smoothstep(0.0, 0.08, cover);
    // Preserve local day/night/block lighting instead of emitting bright foam in darkness.
    color.rgb = mix(color.rgb, vec3(0.89, 0.93, 0.95) * waves_light, foam);
    color.a = max(color.a, foam * 0.95);
    return color;
}
