package dev.kirisame.waves.math;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small lexical adapter for Iris's already preprocessed, compatibility-style terrain sources. */
public final class ShaderPatcher {
    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void\\s*)?\\)");
    private static final Pattern ENTITY = Pattern.compile("\\b(?:attribute|in)\\s+(float|vec[234])\\s+mc_Entity\\b");
    private static final Pattern TOKENS = Pattern.compile("\\b(gl_Vertex|gl_Normal|gl_Color|ftransform)\\b");
    private static final Pattern DERIVATIVES = Pattern.compile("\\b(dFd[xy](?:Fine|Coarse)?)(?=\\s*\\()");
    /** One normal or tangent frame per triangle, which would turn the displaced sea into facets. */
    private static final Pattern FLAT = Pattern.compile("\\bflat(\\s+(?:in|out|varying)\\s+(?:(?:highp|mediump|lowp)\\s+)?(?:vec3|mat3)\\s+[^;{}]*;)");
    private static final Pattern FRAME = Pattern.compile("(?i)normal|tbn|tangent");
    private static final String VARYINGS = """

            varying vec3 waves_replacement_pos;
            varying float waves_replacement_water;
            varying vec3 waves_smooth_pos;
            varying vec3 waves_smooth_view;
            varying vec3 waves_smooth_normal;
            varying vec3 waves_smooth_normal_view;
            varying vec3 waves_film;
            """;

    private ShaderPatcher() {}

    public static String patch(String source, String library) { return patch(source, library, true); }
    /** @param fragmentFollows the fragment stage reads this output directly and gets the matching patch */
    public static String patch(String source, String library, boolean fragmentFollows) {
        if (source == null) return null;
        String code = maskComments(source);
        // Core-profile/custom attribute packs need a dedicated adapter. Leave them untouched.
        if (code.contains("waves_original_main") || !code.matches("(?s).*\\b(gl_Vertex|ftransform)\\b.*")) return source;
        Matcher main = MAIN.matcher(code);
        if (!main.find()) return source;
        int mainName = code.indexOf("main", main.start());
        source = source.substring(0, mainName) + "waves_original_main" + source.substring(mainName + 4);
        code = maskComments(source);
        Matcher entity = ENTITY.matcher(code);
        boolean declared = entity.find();
        String material = declared && entity.group(1).equals("float") ? "mc_Entity" : "mc_Entity.x";
        if (!declared && Pattern.compile("\\bmc_Entity\\b").matcher(code).find()) return source.replace("waves_original_main", "main");

        Matcher token = TOKENS.matcher(code);
        StringBuilder rewritten = new StringBuilder();
        int end = 0;
        while (token.find()) {
            if (token.start() < end) continue;
            rewritten.append(source, end, token.start());
            switch (token.group()) {
                case "gl_Vertex" -> { rewritten.append("waves_vertex"); end = token.end(); }
                case "gl_Normal" -> { rewritten.append("waves_normal"); end = token.end(); }
                case "gl_Color" -> { rewritten.append("waves_color"); end = token.end(); }
                default -> {
                    Matcher call = Pattern.compile("\\s*\\(\\s*\\)").matcher(code);
                    call.region(token.end(), code.length());
                    if (!call.lookingAt()) return source.replace("waves_original_main", "main");
                    rewritten.append("(gl_ModelViewProjectionMatrix * waves_vertex)");
                    end = call.end();
                }
            }
        }
        rewritten.append(source, end, source.length());
        source = fragmentFollows ? smoothFrames(rewritten.toString()) : rewritten.toString();
        int insertion = preambleEnd(maskComments(source));
        String declarations = "\n" + (declared ? "" : "attribute vec4 mc_Entity;\n")
                + "vec4 waves_vertex = vec4(0.0);\nvec3 waves_normal = vec3(0.0, 1.0, 0.0);\nvec4 waves_color = vec4(1.0);\n" + VARYINGS + library + "\n";
        return source.substring(0, insertion) + declarations + source.substring(insertion)
                + "\nvoid main() {\n"
                + "  waves_normal = gl_Normal;\n"
                + "  waves_vertex = gl_Vertex;\n"
                + "  waves_color = gl_Color;\n"
                + "  waves_film = vec3(1.0, 0.0, 0.0);\n"
                // The run-up sheet arrives already displaced; its vertex alpha is film thickness, not occlusion.
                + "  if (waves_sheet > 0.5) { waves_film = vec3(waves_color.a, gl_Vertex.x + waves_noise_x, gl_Vertex.z + waves_noise_z); waves_color.a = 1.0; }\n"
                + "  else waves_vertex = waves_displace(gl_Vertex, gl_Normal, " + material + ", waves_normal);\n"
                + "  waves_smooth_pos = waves_vertex.xyz;\n"
                + "  waves_smooth_view = (gl_ModelViewMatrix * waves_vertex).xyz;\n"
                + "  waves_smooth_normal = waves_normal;\n"
                + "  waves_smooth_normal_view = (gl_ModelViewMatrix * vec4(waves_normal, 0.0)).xyz;\n"
                + "  waves_replacement_pos = gl_Vertex.xyz;\n"
                + "  waves_replacement_water = waves_water_id >= 0.0 && abs(" + material + " - waves_water_id) < 0.25 ? 1.0 : 0.0;\n"
                + "  waves_original_main();\n}\n";
    }

    public static String patchFragment(String source, String library) {
        if (source == null) return null;
        String code = maskComments(source);
        if (code.contains("waves_original_fragment")) return source;
        Matcher main = MAIN.matcher(code);
        if (!main.find()) return source;
        int name = code.indexOf("main", main.start());
        source = smoothFrames(source.substring(0, name) + "waves_original_fragment" + source.substring(name + 4));
        var derivatives = new java.util.TreeSet<String>();
        Matcher derivative = DERIVATIVES.matcher(maskComments(source));
        var rewritten = new StringBuilder();
        int end = 0;
        while (derivative.find()) {
            derivatives.add(derivative.group(1));
            rewritten.append(source, end, derivative.start()).append("waves_").append(derivative.group(1));
            end = derivative.end();
        }
        source = rewritten.append(source, end, source.length()).toString();
        int insertion = preambleEnd(maskComments(source));
        var declarations = new StringBuilder(VARYINGS).append(library).append('\n');
        if (!derivatives.isEmpty()) declarations.append(SMOOTH_DERIVATIVE);
        for (String function : derivatives) {
            for (String type : new String[]{"float", "vec2", "vec4"})
                declarations.append(type).append(" waves_").append(function).append('(').append(type).append(" p) { return ").append(function).append("(p); }\n");
            declarations.append("vec3 waves_").append(function).append("(vec3 p) { return waves_smooth_derivative(")
                    .append(function).append("(p), ").append(function).append("(waves_smooth_view), ").append(function).append("(waves_smooth_pos)); }\n");
        }
        return source.substring(0, insertion) + declarations + source.substring(insertion)
                + "\nvoid main() { if (waves_film.x < 0.999 && waves_film_gap(waves_film)) discard; if (waves_surface_replace > 0.5 && waves_replacement_water > 0.5 && waves_cell_covered(waves_replacement_pos.xz) > 0.5 && abs(normalize(cross(dFdx(waves_replacement_pos), dFdy(waves_replacement_pos))).y) < 0.1) discard; waves_original_fragment(); }\n";
    }

    /**
     * Packs may rebuild the surface normal from screen derivatives of a position, which gives one normal per triangle.
     * Tilting those derivatives into the tangent plane of the interpolated wave normal keeps their formulas working.
     */
    private static final String SMOOTH_DERIVATIVE = """
            vec3 waves_smooth_derivative(vec3 d, vec3 view, vec3 local) {
                vec3 facet = cross(dFdx(waves_smooth_view), dFdy(waves_smooth_view));
                if (waves_replacement_water < 0.5) return d;
                float inView = distance(d, view), inWorld = distance(d, local);
                // Anything that is not a position on this surface keeps its own derivative.
                if (min(inView, inWorld) > 0.08 * length(view) + 0.0005 || dot(facet, facet) == 0.0) return d;
                bool useView = inView <= inWorld;
                vec3 eye = -normalize(useView ? waves_smooth_view : waves_smooth_pos);
                vec3 normal = normalize(useView ? waves_smooth_normal_view : waves_smooth_normal);
                // Near a crest line the smooth normal can point away from a triangle that is still in view.
                float facing = abs(dot(normalize(facet), normalize(waves_smooth_view)));
                if (dot(waves_smooth_normal_view, facet) * dot(facet, waves_smooth_view) > 0.0) normal = -normal;
                normal = normalize(normal + eye * max(0.0, 0.5 * facing - dot(normal, eye)));
                return d - normal * dot(d, normal);
            }
            """;

    /** Only the flat normal, tangent and TBN varyings; IDs and other flat values stay as they are. */
    private static String smoothFrames(String source) {
        Matcher matcher = FLAT.matcher(maskComments(source));
        var result = new StringBuilder();
        int end = 0;
        while (matcher.find()) {
            if (!FRAME.matcher(matcher.group(1)).find()) continue;
            result.append(source, end, matcher.start()).append("    ");
            end = matcher.start() + 4;
        }
        return result.append(source, end, source.length()).toString();
    }

    private static int preambleEnd(String code) {
        int offset = 0;
        while (offset < code.length()) {
            int newline = code.indexOf('\n', offset);
            int next = newline < 0 ? code.length() : newline + 1;
            String line = code.substring(offset, next).trim();
            if (!line.isEmpty() && !line.startsWith("#")) return offset;
            offset = next;
        }
        return offset;
    }

    // Preserve byte offsets/newlines while excluding comment contents from all token searches.
    public static String maskComments(String source) {
        char[] chars = source.toCharArray();
        boolean block = false, line = false;
        for (int i = 0; i < chars.length; i++) {
            if (line) {
                if (chars[i] == '\n') line = false;
                else chars[i] = ' ';
            } else if (block) {
                if (chars[i] == '*' && i + 1 < chars.length && chars[i + 1] == '/') {
                    chars[i] = chars[++i] = ' '; block = false;
                } else if (chars[i] != '\n' && chars[i] != '\r') chars[i] = ' ';
            } else if (chars[i] == '/' && i + 1 < chars.length) {
                if (chars[i + 1] == '/') { chars[i] = chars[++i] = ' '; line = true; }
                else if (chars[i + 1] == '*') { chars[i] = chars[++i] = ' '; block = true; }
            }
        }
        return new String(chars);
    }
}
