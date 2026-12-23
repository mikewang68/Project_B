"""Build V6.2 High-Detail Bulk Cement & Fly-Ash Line (1:1 CAD A-A Section Tipper + 42m3 Hopper + 4-Color Silos + Dual-Rule 7deg Air Slides + DF4D Loco + Dual-Container Consist) in Blender 5.2+."""
import json
import math
import sys
from pathlib import Path
import bpy
import bmesh
from mathutils import Vector

sys.path.insert(0, str(Path(__file__).resolve().parent))
from v6_blender_utils import add_signboard, attach_pbr_textures, export_merged_draco_glb, make_sign_material

PROJECT = Path(r"D:\智慧仓储项目\dt-system")
LAYOUT = json.loads((PROJECT / "apps/admin/src/twin3d/siteLayoutV4.json").read_text(encoding="utf-8"))
EXPORT_DIR = PROJECT / "apps/admin/public/models"
BLEND_PATH = PROJECT / "assets/3d/blender/ash_line_v4.blend"

BULK = LAYOUT["ash"]
ORIGIN = BULK["origin"]


def clear():
    bpy.ops.object.select_all(action="SELECT")
    bpy.ops.object.delete(use_global=False)
    for c in list(bpy.data.collections):
        bpy.data.collections.remove(c)
    for m in list(bpy.data.meshes):
        if m.users == 0:
            bpy.data.meshes.remove(m)


def col(name):
    c = bpy.data.collections.new(name)
    bpy.context.scene.collection.children.link(c)
    return c


def mat(name, color, metallic=0.25, roughness=0.42, alpha=1.0, emission=None, strength=1.8):
    m = bpy.data.materials.get(name) or bpy.data.materials.new(name)
    m.use_nodes = True
    bsdf = next(n for n in m.node_tree.nodes if n.type == "BSDF_PRINCIPLED")
    bsdf.inputs["Base Color"].default_value = (*color, alpha)
    bsdf.inputs["Metallic"].default_value = metallic
    bsdf.inputs["Roughness"].default_value = roughness
    if emission:
        bsdf.inputs["Emission Color"].default_value = (*emission, 1.0)
        bsdf.inputs["Emission Strength"].default_value = strength
    if alpha < 1.0:
        try:
            m.surface_render_method = "DITHERED"
        except Exception:
            pass
    return m


def cube(target, name, dims, loc, material, bevel=0.0):
    me = bpy.data.meshes.new(name)
    bm = bmesh.new()
    bmesh.ops.create_cube(bm, size=1.0)
    bmesh.ops.scale(bm, vec=dims, verts=bm.verts)
    if bevel > 0.0:
        bmesh.ops.bevel(bm, geom=list(bm.edges), offset=bevel, segments=1, affect="EDGES")
    bm.to_mesh(me)
    bm.free()
    me.materials.append(material)
    o = bpy.data.objects.new(name, me)
    o.location = loc
    target.objects.link(o)
    return o


def cyl(target, name, radius, depth, loc, material, verts=40, smooth=True):
    me = bpy.data.meshes.new(name)
    bm = bmesh.new()
    bmesh.ops.create_cone(bm, cap_ends=True, cap_tris=False, segments=verts, radius1=radius, radius2=radius, depth=depth)
    bm.to_mesh(me)
    bm.free()
    if smooth:
        for poly in me.polygons:
            poly.use_smooth = abs(poly.normal.z) < 0.85
    me.materials.append(material)
    o = bpy.data.objects.new(name, me)
    o.location = loc
    target.objects.link(o)
    return o


def cone(target, name, r1, r2, depth, loc, material, verts=48, smooth=True):
    me = bpy.data.meshes.new(name)
    bm = bmesh.new()
    bmesh.ops.create_cone(bm, cap_ends=True, cap_tris=False, segments=verts, radius1=r1, radius2=r2, depth=depth)
    bm.to_mesh(me)
    bm.free()
    if smooth:
        for poly in me.polygons:
            poly.use_smooth = abs(poly.normal.z) < 0.85
    me.materials.append(material)
    o = bpy.data.objects.new(name, me)
    o.location = loc
    target.objects.link(o)
    return o


def open_rect_pyramid(target, name, w_bot, d_bot, w_top, d_top, z_bot, z_top, wall_t, cx, cy, outer_mat, inner_mat=None):
    """Build a watertight 4-sided hollow rectangular pyramidal steel hopper (NO top/bottom cap, ZERO corner gaps!)."""
    me = bpy.data.meshes.new(name)
    bm = bmesh.new()
    hbo_x, hbo_y = w_bot / 2.0, d_bot / 2.0
    hto_x, hto_y = w_top / 2.0, d_top / 2.0
    hbi_x, hbi_y = max(0.15, hbo_x - wall_t), max(0.15, hbo_y - wall_t)
    hti_x, hti_y = max(0.20, hto_x - wall_t), max(0.20, hto_y - wall_t)

    corners = ((-1, -1), (1, -1), (1, 1), (-1, 1))
    bo = [bm.verts.new((sx * hbo_x, sy * hbo_y, z_bot)) for sx, sy in corners]
    to = [bm.verts.new((sx * hto_x, sy * hto_y, z_top)) for sx, sy in corners]
    bi = [bm.verts.new((sx * hbi_x, sy * hbi_y, z_bot)) for sx, sy in corners]
    ti = [bm.verts.new((sx * hti_x, sy * hti_y, z_top)) for sx, sy in corners]

    inner_idx = 1 if inner_mat is not None else 0
    for i in range(4):
        j = (i + 1) % 4
        f_out = bm.faces.new((bo[i], bo[j], to[j], to[i]))
        f_out.material_index = 0
        f_in = bm.faces.new((ti[i], ti[j], bi[j], bi[i]))
        f_in.material_index = inner_idx
        f_top = bm.faces.new((to[i], to[j], ti[j], ti[i]))
        f_top.material_index = 0
        f_bot = bm.faces.new((bi[i], bi[j], bo[j], bo[i]))
        f_bot.material_index = 0

    bmesh.ops.recalc_face_normals(bm, faces=bm.faces[:])
    bm.to_mesh(me)
    bm.free()
    me.materials.append(outer_mat)
    if inner_mat is not None:
        me.materials.append(inner_mat)
    o = bpy.data.objects.new(name, me)
    o.location = (cx, cy, 0.0)
    target.objects.link(o)
    return o


def flanged_pipe(target, name, start, end, radius, pipe_mat, flange_mat=None, n_flanges=2, verts=20):
    """Build a continuous 3D cylindrical steel pipe between start & end with bolted circular flange collars."""
    s, e = Vector(start), Vector(end)
    v = e - s
    if v.length < 0.02:
        return None
    q = Vector((0, 0, 1)).rotation_difference(v.normalized())
    pipe = cyl(target, name, radius, v.length, (s + e) / 2.0, pipe_mat, verts=verts)
    pipe.rotation_mode = "QUATERNION"
    pipe.rotation_quaternion = q
    f_mat = flange_mat or pipe_mat
    if n_flanges >= 2:
        for f_i in range(n_flanges):
            u = 0.03 + 0.94 * (f_i / (n_flanges - 1))
            fp = s + v * u
            fl = cyl(target, f"{name}-fl-{f_i}", radius + 0.065, 0.055, fp, f_mat, verts=verts)
            fl.rotation_mode = "QUATERNION"
            fl.rotation_quaternion = q
    return pipe


def beam(target, name, start, end, thickness, material):
    s, e = Vector(start), Vector(end)
    v = e - s
    if v.length < 0.01:
        return None
    o = cube(target, name, (thickness, thickness, v.length), (s + e) / 2, material, min(0.025, thickness * 0.08))
    o.rotation_mode = "QUATERNION"
    o.rotation_quaternion = Vector((0, 0, 1)).rotation_difference(v.normalized())
    return o


def rect_beam(target, name, start, end, width_y, height_z, material):
    """Build sloped rectangular box duct/trough along X or Y axis with exact inclination."""
    s, e = Vector(start), Vector(end)
    v = e - s
    if v.length < 0.01:
        return None
    dx, dy, dz = v.x, v.y, v.z
    horiz = math.hypot(dx, dy)
    o = cube(target, name, (v.length, width_y, height_z), (s + e) / 2, material, 0.015)
    yaw = math.atan2(dy, dx)
    pitch = -math.atan2(dz, horiz)
    o.rotation_euler = (0.0, pitch, yaw)
    return o


def local(cad_x, cad_y):
    return (cad_x - ORIGIN[0], cad_y - ORIGIN[1])


def export_group(objects, filename, anchor=(0.0, 0.0, 0.0)):
    export_merged_draco_glb(
        [o for o in objects if o is not None],
        EXPORT_DIR / filename,
        anchor=anchor,
        large_scene=("ash-core" in filename),
    )


def add_rail_track(target, track_id, cad_y, x_min, x_max, rail_mat, tie_mat, ballast_mat, buffer_mat=None):
    lx0, ly = local(x_min, cad_y)
    lx1, _ = local(x_max, cad_y)
    length = lx1 - lx0
    cx = (lx0 + lx1) / 2
    cube(target, f"{track_id}-ballast-base", (length, 3.8, 0.14), (cx, ly, 0.07), ballast_mat, 0.04)
    cube(target, f"{track_id}-ballast-crown", (length, 2.9, 0.12), (cx, ly, 0.16), ballast_mat, 0.03)
    for dy in (-0.7175, 0.7175):
        cube(target, f"{track_id}-rail-foot", (length, 0.15, 0.05), (cx, ly + dy, 0.24), rail_mat)
        cube(target, f"{track_id}-rail-head", (length, 0.08, 0.16), (cx, ly + dy, 0.31), rail_mat, 0.01)
    tie_count = 160
    for i in range(tie_count):
        tx = lx0 + i * length / (tie_count - 1)
        cube(target, f"{track_id}-tie", (0.26, 2.55, 0.16), (tx, ly, 0.16), tie_mat, 0.02)
    if buffer_mat is not None:
        bx = lx1 - 1.2
        cube(target, f"{track_id}-buffer-beam", (0.35, 2.45, 0.42), (bx, ly, 1.25), buffer_mat, 0.03)
        for dy in (-0.72, 0.72):
            beam(target, f"{track_id}-buffer-leg-f-{dy:.2f}", (bx - 1.35, ly + dy, 0.32), (bx, ly + dy, 1.25), 0.16, buffer_mat)
            beam(target, f"{track_id}-buffer-leg-b-{dy:.2f}", (bx + 1.05, ly + dy, 0.32), (bx, ly + dy, 1.25), 0.16, buffer_mat)


def build_df4d_locomotive_actor(target, body_teal_mat, cream_mat, red_stripe_mat, yellow_mat, dark_mat, glass_mat, silver_mat, headlight_mat):
    """Build authentic Chinese DF4D/DF8B symmetrical double-cab full-width box-body mainline diesel locomotive.
    - Wheel bottoms sit at local Z = 0.0 (rides cleanly on RAIL_TOP_Z = 0.39m).
    - Full-width 3.28m enclosed body, 20.6m body length, couplers centered at X = +-10.55m (21.1m pitch).
    - Symmetrical slanted windshields, dual nose chevrons, side louver grilles, twin roof radiator fans & Co-Co 3-axle bogies.
    """
    objs = [
        # Heavy main underframe & yellow walkway sill stripes
        cube(target, "df4d-underframe", (20.4, 3.26, 0.44), (0.0, 0.0, 1.26), dark_mat, 0.04),
        cube(target, "df4d-sill-s", (20.44, 0.08, 0.18), (0.0, -1.63, 1.28), yellow_mat),
        cube(target, "df4d-sill-n", (20.44, 0.08, 0.18), (0.0, 1.63, 1.28), yellow_mat),
        # Central 9000L underbelly fuel tank & battery boxes between Co-Co bogies
        cube(target, "df4d-fuel-tank", (5.6, 2.68, 0.86), (0.0, 0.0, 0.68), dark_mat, 0.06),
        cyl(target, "df4d-air-res-s", 0.28, 3.8, (0.0, -1.36, 0.88), dark_mat, 18),
        cyl(target, "df4d-air-res-n", 0.28, 3.8, (0.0, 1.36, 0.88), dark_mat, 18),

        # Full-width enclosed box carbody: lower teal skirt + warm cream waist band + upper teal body + silver arched roof
        cube(target, "df4d-body-lower", (19.6, 3.22, 1.18), (0.0, 0.0, 2.06), body_teal_mat, 0.05),
        cube(target, "df4d-body-waist", (19.68, 3.25, 0.66), (0.0, 0.0, 2.94), cream_mat, 0.02),
        cube(target, "df4d-waist-red-low", (19.72, 3.27, 0.12), (0.0, 0.0, 2.58), red_stripe_mat),
        cube(target, "df4d-waist-red-up", (19.72, 3.27, 0.10), (0.0, 0.0, 3.30), red_stripe_mat),
        cube(target, "df4d-body-upper", (18.9, 3.18, 0.94), (0.0, 0.0, 3.72), body_teal_mat, 0.06),
        cube(target, "df4d-roof-arch", (18.4, 2.96, 0.34), (0.0, 0.0, 4.30), silver_mat, 0.08),

        # Rooftop details: 2 large circular cooling fan grilles + central exhaust stack + horn pods + AC units
        cyl(target, "df4d-fan-ring-1", 0.82, 0.16, (4.2, 0.0, 4.50), dark_mat, 28),
        cyl(target, "df4d-fan-hub-1", 0.34, 0.20, (4.2, 0.0, 4.52), silver_mat, 20),
        cyl(target, "df4d-fan-ring-2", 0.82, 0.16, (-4.2, 0.0, 4.50), dark_mat, 28),
        cyl(target, "df4d-fan-hub-2", 0.34, 0.20, (-4.2, 0.0, 4.52), silver_mat, 20),
        cube(target, "df4d-exhaust-stack", (1.15, 0.76, 0.28), (0.2, 0.0, 4.54), dark_mat, 0.03),
        cube(target, "df4d-cab-ac-1", (1.25, 1.35, 0.22), (7.6, 0.0, 4.52), cream_mat, 0.03),
        cube(target, "df4d-cab-ac-2", (1.25, 1.35, 0.22), (-7.6, 0.0, 4.52), cream_mat, 0.03),
    ]
    objs[4].rotation_euler.y = math.radians(90)
    objs[5].rotation_euler.y = math.radians(90)

    # Symmetrical Cab I (+X) & Cab II (-X) slanted nose faces, windshields, chevrons, headlights, plow & couplers
    for sign_x in (-1.0, 1.0):
        # Lower vertical nose apron + crimson chevron V-shield
        objs.append(cube(target, f"df4d-nose-low-{sign_x:+.0f}", (0.52, 3.18, 1.48), (sign_x * 9.85, 0.0, 2.20), cream_mat, 0.05))
        objs.append(cube(target, f"df4d-nose-red-{sign_x:+.0f}", (0.56, 2.65, 0.56), (sign_x * 9.88, 0.0, 2.08), red_stripe_mat, 0.03))
        objs.append(cube(target, f"df4d-nose-emblem-{sign_x:+.0f}", (0.60, 0.56, 0.36), (sign_x * 9.90, 0.0, 2.48), yellow_mat, 0.02))
        # Slanted upper cab front mask & twin panoramic windshields
        upper_mask = cube(target, f"df4d-nose-up-{sign_x:+.0f}", (0.72, 3.12, 1.36), (sign_x * 9.52, 0.0, 3.56), body_teal_mat, 0.05)
        upper_mask.rotation_euler.y = math.radians(sign_x * -14.0)
        objs.append(upper_mask)
        for wy_win in (-0.78, 0.78):
            win = cube(target, f"df4d-windshield-{sign_x:+.0f}-{wy_win:+.1f}", (0.14, 1.18, 0.78), (sign_x * 9.84, wy_win, 3.58), glass_mat, 0.01)
            win.rotation_euler.y = math.radians(sign_x * -14.0)
            objs.append(win)
        # Cab side windows & recessed crew entry doors with vertical yellow grab irons
        for wy_side in (-1.62, 1.62):
            objs.append(cube(target, f"df4d-cab-sidewin-{sign_x:+.0f}-{wy_side:+.1f}", (1.58, 0.08, 0.74), (sign_x * 8.35, wy_side, 3.56), glass_mat))
            objs.append(cube(target, f"df4d-cab-door-{sign_x:+.0f}-{wy_side:+.1f}", (0.72, 0.06, 1.72), (sign_x * 7.05, wy_side, 2.56), dark_mat))
            objs.append(cyl(target, f"df4d-grab-l-{sign_x:+.0f}-{wy_side:+.1f}", 0.025, 1.65, (sign_x * 6.62, wy_side * 1.02, 2.45), yellow_mat, 10))
            objs.append(cyl(target, f"df4d-grab-r-{sign_x:+.0f}-{wy_side:+.1f}", 0.025, 1.65, (sign_x * 7.48, wy_side * 1.02, 2.45), yellow_mat, 10))
        # Twin central high-intensity headlights + twin lower marker lamps
        objs.append(cube(target, f"df4d-hl-main-{sign_x:+.0f}", (0.16, 0.64, 0.30), (sign_x * 10.12, 0.0, 2.86), headlight_mat, 0.02))
        objs.append(cube(target, f"df4d-hl-top-{sign_x:+.0f}", (0.16, 0.42, 0.24), (sign_x * 9.52, 0.0, 4.22), headlight_mat, 0.02))
        for wy_mk in (-1.08, 1.08):
            objs.append(cube(target, f"df4d-marker-{sign_x:+.0f}-{wy_mk:+.1f}", (0.14, 0.28, 0.20), (sign_x * 10.12, wy_mk, 1.72), headlight_mat))
        # Heavy angled snowplow / pilot & Janney automatic coupler centered at X = +-10.55m, Z = 1.02m
        objs.append(cube(target, f"df4d-plow-{sign_x:+.0f}", (0.48, 3.04, 0.66), (sign_x * 10.02, 0.0, 0.72), red_stripe_mat, 0.04))
        objs.append(cube(target, f"df4d-plow-stripe-{sign_x:+.0f}", (0.50, 3.06, 0.14), (sign_x * 10.03, 0.0, 0.94), yellow_mat))
        objs.append(cube(target, f"df4d-coupler-shank-{sign_x:+.0f}", (0.85, 0.34, 0.28), (sign_x * 10.35, 0.0, 1.02), dark_mat, 0.02))
        objs.append(cube(target, f"df4d-coupler-knuckle-{sign_x:+.0f}", (0.42, 0.48, 0.36), (sign_x * 10.58, 0.0, 1.02), dark_mat, 0.03))

    # Machine room side ventilation louver grilles & equipment room windows
    for lx_win in (-4.8, -2.4, 0.0, 2.4, 4.8):
        for wy_s in (-1.63, 1.63):
            objs.append(cube(target, f"df4d-side-louver-{lx_win:+.1f}-{wy_s:+.1f}", (1.42, 0.06, 0.68), (lx_win, wy_s, 3.66), silver_mat, 0.01))
            if abs(lx_win) < 3.0:
                objs.append(cube(target, f"df4d-mach-win-{lx_win:+.1f}-{wy_s:+.1f}", (0.86, 0.07, 0.46), (lx_win, wy_s * 1.005, 2.94), glass_mat))

    # Dual Co-Co 3-axle heavy cast-steel bogies (wheel bottom at Z = 0.0!)
    for bx in (-5.75, 5.75):
        objs.append(cube(target, f"df4d-bogie-frame-{bx:+.1f}", (4.75, 2.82, 0.48), (bx, 0.0, 0.74), dark_mat, 0.04))
        for sx_sp in (-0.95, 0.95):
            for wy_sp in (-1.26, 1.26):
                objs.append(cyl(target, f"df4d-coil-spring-{bx:+.1f}-{sx_sp:+.1f}-{wy_sp:+.1f}", 0.14, 0.36, (bx + sx_sp, wy_sp, 0.98), yellow_mat, 12))
        for wx in (-1.80, 0.0, 1.80):
            for wy in (-0.78, 0.78):
                w = cyl(target, f"df4d-wheel-{bx:+.1f}-{wx:+.1f}-{wy:+.1f}", 0.525, 0.16, (bx + wx, wy, 0.525), silver_mat, 24)
                w.rotation_euler.x = math.radians(90)
                hub = cyl(target, f"df4d-axlebox-{bx:+.1f}-{wx:+.1f}-{wy:+.1f}", 0.20, 0.28, (bx + wx, wy * 1.24, 0.525), dark_mat, 14)
                hub.rotation_euler.x = math.radians(90)
                objs.extend([w, hub])
    return objs


def make_container_flatcar_chassis(target, prefix, deck_mat, bogie_mat, wheel_mat, yellow_mat):
    """Build Authentic 1:1 Chinese Railway X70 Dual-20ft Container Flatcar Chassis:
    - True 13.40m deck (-6.70m .. +6.70m) carrying TWO 6.058m ISO 20ft containers at dx = -3.26m and +3.26m (0.462m center twistlock gap — 93.9% deck fill!).
    - Wheel bottoms sit at Z = 0.0; Type-13 couplers reach +-7.18m for seamless 14.36m car-to-car coupling!
    """
    objs = [
        cube(target, f"{prefix}-deck", (13.40, 2.96, 0.22), (0.0, 0.0, 1.19), deck_mat, 0.03),
        cube(target, f"{prefix}-sill-s", (13.44, 0.18, 0.38), (0.0, -1.45, 1.12), yellow_mat, 0.02),
        cube(target, f"{prefix}-sill-n", (13.44, 0.18, 0.38), (0.0, 1.45, 1.12), yellow_mat, 0.02),
        cube(target, f"{prefix}-fishbelly-spine", (13.56, 0.62, 0.42), (0.0, 0.0, 0.92), bogie_mat, 0.02),
        # Transverse bolster crossbeams at ends & center twistlock bridge
        cube(target, f"{prefix}-center-bolster-w", (0.24, 2.92, 0.12), (-0.28, 0.0, 1.29), yellow_mat, 0.01),
        cube(target, f"{prefix}-center-bolster-e", (0.24, 2.92, 0.12), (0.28, 0.0, 1.29), yellow_mat, 0.01),
        cube(target, f"{prefix}-bogie-bolster-w", (0.34, 2.92, 0.24), (-4.65, 0.0, 1.06), bogie_mat, 0.01),
        cube(target, f"{prefix}-bogie-bolster-e", (0.34, 2.92, 0.24), (4.65, 0.0, 1.06), bogie_mat, 0.01),
        cube(target, f"{prefix}-endbeam-w", (0.26, 2.96, 0.40), (-6.62, 0.0, 1.12), bogie_mat, 0.02),
        cube(target, f"{prefix}-endbeam-e", (0.26, 2.96, 0.40), (6.62, 0.0, 1.12), bogie_mat, 0.02),
        # Underframe air brake cylinder, auxiliary air reservoir & side handbrake wheel
        cyl(target, f"{prefix}-air-tank", 0.22, 1.45, (-1.15, -0.72, 0.84), bogie_mat, 16),
        cyl(target, f"{prefix}-brake-cyl", 0.16, 0.92, (1.15, 0.72, 0.86), bogie_mat, 14),
        cyl(target, f"{prefix}-handbrake", 0.24, 0.08, (-5.85, -1.52, 1.06), yellow_mat, 16),
        # Type-13 knuckle couplers at +-7.18m (14.36m exact pitch!)
        cube(target, f"{prefix}-coupler-w", (0.86, 0.34, 0.26), (-6.92, 0.0, 1.02), bogie_mat, 0.02),
        cube(target, f"{prefix}-knuckle-w", (0.40, 0.44, 0.34), (-7.18, 0.0, 1.02), bogie_mat, 0.03),
        cube(target, f"{prefix}-coupler-e", (0.86, 0.34, 0.26), (6.92, 0.0, 1.02), bogie_mat, 0.02),
        cube(target, f"{prefix}-knuckle-e", (0.40, 0.44, 0.34), (7.18, 0.0, 1.02), bogie_mat, 0.03),
    ]
    objs[10].rotation_euler.y = math.radians(90)
    objs[11].rotation_euler.y = math.radians(90)
    objs[12].rotation_euler.x = math.radians(90)
    # 8 ISO F-TR yellow twistlock pedestals for TWO 20ft bulk containers centered at dx = -3.26m and +3.26m (true 0.462m inter-box gap!)
    for slot_cx in (-3.26, 3.26):
        for lx_iso in (-2.94, 2.94):
            for ly_iso in (-1.14, 1.14):
                objs.append(cube(target, f"{prefix}-twistlock-{slot_cx:+.2f}-{lx_iso:+.2f}-{ly_iso:+.2f}", (0.24, 0.24, 0.12), (slot_cx + lx_iso, ly_iso, 1.34), yellow_mat, 0.01))
    # Dual K6 2-axle freight bogies at +-4.65m (9.30m real X70 bogie centers!)
    for bx in (-4.65, 4.65):
        objs.append(cube(target, f"{prefix}-bogie-{bx:+.2f}", (2.56, 2.35, 0.36), (bx, 0.0, 0.56), bogie_mat, 0.03))
        for wx in (-0.86, 0.86):
            for wy in (-0.75, 0.75):
                w = cyl(target, f"{prefix}-wheel-{bx:+.2f}-{wx:+.2f}-{wy:+.2f}", 0.43, 0.14, (bx + wx, wy, 0.43), wheel_mat, 22)
                w.rotation_euler.x = math.radians(90)
                objs.append(w)
    return objs


def make_closed_20ft_bulk_container(target, prefix, offset_xyz, cyan_body_mat, white_frame_mat, yellow_mat, dark_mat):
    """Build closed CAD cyan/white 20ft vertical-corrugated bulk container at offset_xyz (used for dual-container train wagons)."""
    ox, oy, oz = offset_xyz
    c_len, c_wid, c_ht = 6.058, 2.438, 2.591
    hx, hy = c_len / 2.0, c_wid / 2.0
    objs = [
        cube(target, f"{prefix}-core", (c_len - 0.14, c_wid - 0.12, c_ht - 0.14), (ox, oy, oz + c_ht / 2.0), cyan_body_mat, 0.01),
        cube(target, f"{prefix}-top-l", (c_len, 0.14, 0.14), (ox, oy - hy + 0.07, oz + c_ht - 0.07), white_frame_mat),
        cube(target, f"{prefix}-top-r", (c_len, 0.14, 0.14), (ox, oy + hy - 0.07, oz + c_ht - 0.07), white_frame_mat),
        cube(target, f"{prefix}-bot-l", (c_len, 0.14, 0.16), (ox, oy - hy + 0.07, oz + 0.08), white_frame_mat),
        cube(target, f"{prefix}-bot-r", (c_len, 0.14, 0.16), (ox, oy + hy - 0.07, oz + 0.08), white_frame_mat),
        cube(target, f"{prefix}-logo-s", (1.85, 0.03, 0.26), (ox - 0.35, oy - hy - 0.01, oz + 1.82), white_frame_mat),
        cube(target, f"{prefix}-logo-n", (1.85, 0.03, 0.26), (ox - 0.35, oy + hy + 0.01, oz + 1.82), white_frame_mat),
        cube(target, f"{prefix}-warn-s", (0.30, 0.03, 0.30), (ox + 2.05, oy - hy - 0.01, oz + 1.82), yellow_mat),
        cube(target, f"{prefix}-warn-n", (0.30, 0.03, 0.30), (ox + 2.05, oy + hy + 0.01, oz + 1.82), yellow_mat),
        # Top loading hatches
        cyl(target, f"{prefix}-hatch-1", 0.30, 0.10, (ox - 1.6, oy, oz + c_ht + 0.03), white_frame_mat, 16),
        cyl(target, f"{prefix}-hatch-2", 0.30, 0.10, (ox + 1.6, oy, oz + c_ht + 0.03), white_frame_mat, 16),
    ]
    for ex_c in (-hx + 0.07, hx - 0.07):
        for ey_c in (-hy + 0.07, hy - 0.07):
            objs.append(cube(target, f"{prefix}-post-{ex_c:+.1f}-{ey_c:+.1f}", (0.15, 0.15, c_ht), (ox + ex_c, oy + ey_c, oz + c_ht / 2.0), white_frame_mat))
    for corr_i in range(16):
        cx_corr = ox - 2.55 + corr_i * (5.10 / 15.0)
        for sy_w in (-hy + 0.02, hy - 0.02):
            objs.append(cube(target, f"{prefix}-rib-{corr_i}-{sy_w:+.1f}", (0.12, 0.05, c_ht - 0.32), (cx_corr, oy + sy_w, oz + c_ht / 2.0), cyan_body_mat))
    # End door locking bars on -X end
    for ly_bar in (-0.82, -0.34, 0.34, 0.82):
        objs.append(cyl(target, f"{prefix}-lockbar-{ly_bar:+.2f}", 0.022, 2.25, (ox - hx - 0.02, oy + ly_bar, oz + 1.30), dark_mat, 10))
    return objs


def add_40_silos_and_4_boxes(
    target,
    cement_shell_mat,
    flyash_shell_mat,
    leg_steel_mat,
    dark_mat,
    cyan_glow,
    emerald_glow,
    yellow_mat,
    silver_mat,
    box_mats,
    sign_mats,
):
    """Build all 40 3000T silos with CAD 12-column bidirectional clear grid (Z_cone >= 4.85m),
    outer roof baghouses, and 4 colored CAD module boundary boxes + signs.
    """
    # CAD 12-column cross-shaped grid leaving 5.0m clear lane BOTH North-South and East-West!
    col_grid_12 = (
        (-5.25, -2.45), (-5.25, 2.45), (5.25, -2.45), (5.25, 2.45),
        (-2.45, -5.25), (2.45, -5.25), (-2.45, 5.25), (2.45, 5.25),
        (-2.45, -2.45), (-2.45, 2.45), (2.45, -2.45), (2.45, 2.45),
    )
    for s in BULK["silos"]:
        sx, sy = local(s["cadX"], s["cadY"])
        r = s.get("diameterM", 12.0) / 2.0  # 6.0m
        is_cement = s.get("material", s.get("cargo")) == "cement"
        shell_mat = cement_shell_mat if is_cement else flyash_shell_mat
        accent = emerald_glow if is_cement else cyan_glow
        is_south_row = s.get("row") == "B"

        # Flush circular concrete foundation pad + Transverse North-South yellow wheel-guide lines (横向倒车进仓!)
        cyl(target, f"{s['id']}-pad-outer", r + 0.65, 0.08, (sx, sy, -0.02), dark_mat, 32)
        cube(target, f"{s['id']}-ns-guide-w", (0.16, 11.4, 0.03), (sx - 1.95, sy, 0.015), yellow_mat)
        cube(target, f"{s['id']}-ns-guide-e", (0.16, 11.4, 0.03), (sx + 1.95, sy, 0.015), yellow_mat)

        # 12 Steel Support Columns on Concrete Pedestals (ZERO bracing across N-S or E-W drive lanes!)
        for c_idx, (cdx, cdy) in enumerate(col_grid_12):
            px, py = sx + cdx, sy + cdy
            cube(target, f"{s['id']}-ped-{c_idx}", (0.64, 0.64, 0.92), (px, py, 0.46), dark_mat, 0.02)
            cyl(target, f"{s['id']}-col-{c_idx}", 0.25, 6.25, (px, py, 4.02), leg_steel_mat, 14)

        # Corner-quadrant high tie-beams ONLY outside the +-2.45m cross-shaped truck lanes (Z = 6.5m)
        for qx in (-1, 1):
            for qy in (-1, 1):
                beam(target, f"{s['id']}-quad-tie-x-{qx}-{qy}", (sx + qx * 2.45, sy + qy * 2.45, 6.75), (sx + qx * 5.25, sy + qy * 2.45, 6.75), 0.22, leg_steel_mat)
                beam(target, f"{s['id']}-quad-tie-y-{qx}-{qy}", (sx + qx * 2.45, sy + qy * 2.45, 6.75), (sx + qx * 2.45, sy + qy * 5.25, 6.75), 0.22, leg_steel_mat)

        # Heavy lower ring girder at Z = 7.15m & High-Clearance Conical Discharge Hopper (cone bottom Z = 4.90m!)
        cyl(target, f"{s['id']}-ring-girder", r + 0.24, 0.64, (sx, sy, 7.15), leg_steel_mat, 40)
        cone(target, f"{s['id']}-hopper", r - 0.20, 1.25, 1.95, (sx, sy, 6.08), shell_mat, 32)
        cyl(target, f"{s['id']}-valve-box", 0.98, 0.42, (sx, sy, 4.98), yellow_mat, 18)

        # Main 48-segment Smooth Cylindrical Silo Body (Z = 7.35m .. 31.35m)
        cyl(target, f"{s['id']}-body", r, 24.0, (sx, sy, 19.35), shell_mat, 48)
        for z_stiff in (11.0, 15.0, 19.0, 23.0, 27.0):
            cyl(target, f"{s['id']}-stiffener-{z_stiff}", r + 0.12, 0.18, (sx, sy, z_stiff), silver_mat, 36)
        for z_band in (13.0, 29.0):
            cyl(target, f"{s['id']}-id-collar-{z_band}", r + 0.15, 0.40, (sx, sy, z_band), accent, 40)

        # External Caged Maintenance Ladder on outer quadrant (never blocking N-S lane)
        lad_ang = math.radians(-45 if is_south_row else 45)
        lx_lad = sx + (r + 0.38) * math.cos(lad_ang)
        ly_lad = sy + (r + 0.38) * math.sin(lad_ang)
        cube(target, f"{s['id']}-ladder-rail", (0.12, 0.50, 26.2), (lx_lad, ly_lad, 18.4), yellow_mat)
        for z_cage in range(9, 32, 3):
            cyl(target, f"{s['id']}-ladder-hoop-{z_cage}", 0.44, 0.10, (lx_lad, ly_lad, float(z_cage)), yellow_mat, 14)

        # Conical Silo Roof + Perimeter Handrail + CAD Outer-Edge Yellow Roof Baghouse Dust Collector
        cone(target, f"{s['id']}-roof", r + 0.24, 1.35, 2.2, (sx, sy, 32.45), leg_steel_mat, 48)
        cyl(target, f"{s['id']}-roof-rail-top", r + 0.18, 0.08, (sx, sy, 32.38), yellow_mat, 36)
        dc_dy = -3.75 if is_south_row else 3.65
        cube(target, f"{s['id']}-roof-baghouse", (1.85, 1.85, 2.35), (sx, sy + dc_dy, 33.95), yellow_mat, 0.04)
        cube(target, f"{s['id']}-roof-baghouse-cap", (2.02, 2.02, 0.20), (sx, sy + dc_dy, 35.20), accent, 0.02)
        cyl(target, f"{s['id']}-radar-gauge", 0.26, 0.72, (sx + 1.85, sy + dc_dy * 0.55, 33.65), accent, 12)

    # 4 Colored CAD Silo Group Boxes (Red 4x2 Cement / Blue 6x2 Fly-Ash I / Green 5x2 Fly-Ash II / Yellow 5x2 Fly-Ash III)
    sign_x_by_mod = {
        "SILO-MOD-01": 3795.0,
        "SILO-MOD-02": 3865.0,
        "SILO-MOD-03": 3921.0,
        "SILO-MOD-04": 3991.0,
    }
    for mod in BULK.get("siloModules", []):
        mid = mod["id"]
        bx0_cad, by0_cad, bx1_cad, by1_cad = mod["bounds"]
        bx0, by0 = local(bx0_cad, by0_cad)
        bx1, by1 = local(bx1_cad, by1_cad)
        b_mat = box_mats.get(mod.get("boxColor", "blue"), cyan_glow)
        mod_w = bx1 - bx0
        mod_d = by1 - by0
        mod_cx = (bx0 + bx1) / 2.0
        mod_cy = (by0 + by1) / 2.0

        # Ground-level West & East colored boundary curbs + flush painted North/South group stripes (truck-friendly!)
        cube(target, f"{mid}-curb-west", (0.28, mod_d, 0.14), (bx0, mod_cy, 0.07), b_mat, 0.02)
        cube(target, f"{mid}-curb-east", (0.28, mod_d, 0.14), (bx1, mod_cy, 0.07), b_mat, 0.02)
        cube(target, f"{mid}-stripe-south", (mod_w, 0.30, 0.03), (mod_cx, by0, 0.015), b_mat)
        cube(target, f"{mid}-stripe-north", (mod_w, 0.30, 0.03), (mod_cx, by1, 0.015), b_mat)

        # Rooftop colored group boundary frame ring at Z = 32.65m (makes the 4 CAD color boxes unmistakable from bird's-eye!)
        cube(target, f"{mid}-roof-frame-s", (mod_w, 0.24, 0.24), (mod_cx, by0 + 0.35, 32.65), b_mat, 0.02)
        cube(target, f"{mid}-roof-frame-n", (mod_w, 0.24, 0.24), (mod_cx, by1 - 0.35, 32.65), b_mat, 0.02)
        cube(target, f"{mid}-roof-frame-w", (0.24, mod_d - 0.7, 0.24), (bx0 + 0.2, mod_cy, 32.65), b_mat, 0.02)
        cube(target, f"{mid}-roof-frame-e", (0.24, mod_d - 0.7, 0.24), (bx1 - 0.2, mod_cy, 32.65), b_mat, 0.02)

        # Centered South-facing rooftop group signboard (clear of elevator towers!)
        sg_cad_x = sign_x_by_mod.get(mid, (bx0_cad + bx1_cad) / 2.0)
        sg_x, sg_y = local(sg_cad_x, by0_cad + 1.1)
        sg_mat = sign_mats.get(mid)
        if sg_mat is not None:
            sg_w = 16.5 if mid == "SILO-MOD-01" else 18.5
            add_signboard(target, f"SIGN-{mid}", width=sg_w, height=4.2, loc=(sg_x, sg_y, 37.2), sign_mat=sg_mat, facing="-Y", thickness=0.24)
            for pdx in (-sg_w * 0.32, sg_w * 0.32):
                cube(target, f"SIGN-{mid}-post-{pdx:+.1f}", (0.28, 0.28, 4.8), (sg_x + pdx, sg_y + 0.2, 34.4), leg_steel_mat)


def add_reserved_silo_rings(target, ring_mat, amber_mat):
    row_ys = BULK["siloRowCentersY"]
    active_xs = {round(s["cadX"]) for s in BULK["silos"]}
    x_min, x_max = BULK["reservedSilosBounds"]
    cx_val = x_min
    idx = 1
    while cx_val <= x_max + 0.5:
        if round(cx_val) not in active_xs:
            for ry in row_ys:
                sx, sy = local(cx_val, ry)
                cyl(target, f"RSV-SILO-{idx:02d}-pad", 6.2, 0.20, (sx, sy, 0.10), ring_mat, 40)
                cyl(target, f"RSV-SILO-{idx:02d}-curb", 5.6, 0.28, (sx, sy, 0.14), amber_mat, 40)
                idx += 1
        cx_val += 14.0


def add_cad_sloped_air_slides(target, steel_mat, airslide_cyan_mat, white_mat, yellow_mat):
    """Build CAD 1:1 Dual-Rule 7.0-deg Gravity-Sloped Air Slides (28 polylines, 10m physical gaps between 4 boxes):
    - NO North-row East-West gallery!
    - Elevator top discharge (+38.79m for Cement Mod 1; +40.51m for Fly-Ash Mod 2/3/4) feeds South Row B (Y=1554.05) at 7.0 deg.
    - South Row B main trunk slopes 7.0 deg down East & West (2+2 for Mod 1, 3+3 for Mod 2, 3+2 asymmetric for Mod 3 & 4).
    - 20 Comb-like transverse branches slope 7.0 deg North (1554.05 -> 1568.05) into Row A silos.
    """
    tan_7 = math.tan(math.radians(7.0))  # 0.1227846
    silos_by_mod = {}
    for s in BULK["silos"]:
        if s["row"] == "B":
            mod_key = s.get("moduleId") or f"SILO-MOD-0{s.get('moduleIndex', 1)}"
            silos_by_mod.setdefault(mod_key, []).append(s["cadX"])
    for k in silos_by_mod:
        silos_by_mod[k].sort()

    complex_by_mod = {
        "SILO-MOD-01": BULK["unloadingComplexes"][0],
        "SILO-MOD-02": BULK["unloadingComplexes"][1],
        "SILO-MOD-03": BULK["unloadingComplexes"][2],
        "SILO-MOD-04": BULK["unloadingComplexes"][3],
    }
    south_cad_y, north_cad_y = BULK["siloRowCentersY"][0], BULK["siloRowCentersY"][1]  # 1554.048, 1568.048

    for mod in BULK.get("siloModules", []):
        mid = mod["id"]
        cols_cad_x = silos_by_mod.get(mid, [])
        rm = complex_by_mod.get(mid)
        if not cols_cad_x or not rm:
            continue
        apex_z = mod.get("airSlideApexZ", 38.79 if mod["material"] == "cement" else 40.51)
        elv_cad_x, elv_cad_y = rm["elevatorCadX"], rm["elevatorCadY"]
        ex, ey = local(elv_cad_x, elv_cad_y)
        _, sy_south = local(elv_cad_x, south_cad_y)
        _, sy_north = local(elv_cad_x, north_cad_y)

        # 1. Elevator head -> South Row B main distributor junction (7.0 deg downward slope!)
        dy_feed = south_cad_y - elv_cad_y  # ~9.0m
        z_junc = apex_z - dy_feed * tan_7
        rect_beam(target, f"{mid}-as-feed-trough", (ex, ey + 1.4, apex_z - 0.17), (ex, sy_south, z_junc), 0.78, 0.56, airslide_cyan_mat)
        rect_beam(target, f"{mid}-as-feed-plenum", (ex, ey + 1.4, apex_z + 0.16), (ex, sy_south, z_junc + 0.33), 0.84, 0.14, white_mat)
        cyl(target, f"{mid}-as-distributor", 0.72, 1.15, (ex, sy_south, z_junc), white_mat, 20)

        # 2. South Row B East & West 7.0-deg sloped main wings (ONLY within this module — 10m physical gap to neighbors!)
        x_west_cad, x_east_cad = cols_cad_x[0], cols_cad_x[-1]
        xw, _ = local(x_west_cad, south_cad_y)
        xe, _ = local(x_east_cad, south_cad_y)
        zw_end = z_junc - abs(elv_cad_x - x_west_cad) * tan_7
        ze_end = z_junc - abs(x_east_cad - elv_cad_x) * tan_7

        for tag_w, x_end, z_end in (("west", xw, zw_end), ("east", xe, ze_end)):
            rect_beam(target, f"{mid}-as-main-{tag_w}", (ex, sy_south, z_junc), (x_end, sy_south, z_end), 0.72, 0.52, airslide_cyan_mat)
            rect_beam(target, f"{mid}-as-cap-{tag_w}", (ex, sy_south, z_junc + 0.30), (x_end, sy_south, z_end + 0.30), 0.78, 0.12, white_mat)
            rect_beam(target, f"{mid}-as-walk-{tag_w}", (ex, sy_south - 0.75, z_junc - 0.22), (x_end, sy_south - 0.75, z_end - 0.22), 0.62, 0.10, steel_mat)
            rect_beam(target, f"{mid}-as-rail-{tag_w}", (ex, sy_south - 1.05, z_junc + 0.55), (x_end, sy_south - 1.05, z_end + 0.55), 0.07, 0.07, yellow_mat)

        # 3. Comb-like 7.0-deg North-going transverse branches (1554.05 -> 1568.05) + vertical drop chutes & trestle bents
        ns_run = north_cad_y - south_cad_y  # 14.0m
        for c_cad_x in cols_cad_x:
            cx_loc, _ = local(c_cad_x, south_cad_y)
            z_col_south = z_junc - abs(c_cad_x - elv_cad_x) * tan_7
            z_col_north = z_col_south - ns_run * tan_7

            # Vertical support bents & feed drop pipe into South Row B silo center (Z = 33.3m)
            cyl(target, f"{mid}-drop-B-{c_cad_x:.0f}", 0.26, max(0.6, z_col_south - 33.2), (cx_loc, sy_south, (z_col_south + 33.2) / 2.0), white_mat, 14)
            for sdx in (-0.42, 0.42):
                h_sup_s = max(0.5, z_col_south - 33.35)
                cube(target, f"{mid}-sup-B-{c_cad_x:.0f}-{sdx:+.2f}", (0.16, 0.16, h_sup_s), (cx_loc + sdx, sy_south - 0.45, 33.35 + h_sup_s / 2.0), steel_mat)

            # Sloped 7.0-deg North branch trough from Row B to Row A
            rect_beam(target, f"{mid}-as-branch-{c_cad_x:.0f}", (cx_loc, sy_south, z_col_south - 0.08), (cx_loc, sy_north, z_col_north), 0.58, 0.44, airslide_cyan_mat)
            rect_beam(target, f"{mid}-as-branch-cap-{c_cad_x:.0f}", (cx_loc, sy_south, z_col_south + 0.18), (cx_loc, sy_north, z_col_north + 0.26), 0.64, 0.10, white_mat)
            # Mid-span steel trestle bent between Row B and Row A
            mid_y = (sy_south + sy_north) / 2.0
            mid_z = (z_col_south + z_col_north) / 2.0
            for sdx in (-0.48, 0.48):
                h_mid = max(1.2, mid_z - 31.8)
                cube(target, f"{mid}-sup-mid-{c_cad_x:.0f}-{sdx:+.2f}", (0.16, 0.16, h_mid), (cx_loc + sdx, mid_y, 31.8 + h_mid / 2.0), steel_mat)
            # Vertical drop pipe into North Row A silo center
            cyl(target, f"{mid}-drop-A-{c_cad_x:.0f}", 0.26, max(0.4, z_col_north - 33.2), (cx_loc, sy_north, (z_col_north + 33.2) / 2.0), white_mat, 14)


def add_unloading_rooms_and_elevators(
    target,
    dark_shed_mat,
    red_frame_mat,
    white_frame_mat,
    cyan_bag_mat,
    green_hood_mat,
    pit_magenta_mat,
    steel_mat,
    dark_mat,
    yellow_mat,
    silver_mat,
    amber_mat,
    sign_hopper_mat,
    sign_exhaust_mat,
):
    """Build 4 Unloading Complexes strictly 1:1 per CAD A-A剖面图 (media_1795573574828_8e5bfc56.png) & Plan:
    1. Unified 13.70m x 11.40m x 9.90m dark vertical-corrugated semi-enclosed unloading shed (4 white/red steel columns + cyan base gussets + concrete pedestals + Z=3.5/6.5m red girts; South wall cutaway window so 75-deg forward tilt & hopper are crystal-clear; East end open).
    2. East-West yellow tipper rails stopping cleanly at East edge of the underground pit (X = 3784.05..3806.94 + dx).
    3. Deep underground concrete pit (Z = 0..-5.20m) + open ground grating + white dual handrails (Z = 0..1.52m) + white 42m3 conical hopper (Z = +0.65..-2.92m) + green/yellow bottom feeder valve + UNDERGROUND conveyor tunnel north into 40m bucket elevator underground boot!
    4. Indoor green 45-deg sloped dust hood + white cross-wall duct (Z=6.4m) -> outdoor dual parallel cyan high-frame pulse-jet baghouse dust collectors (cyan top guardrails, red pulse manifold + 7 white valves, dual lower pyramidal hoppers, 3 braced legs, green 13-deg sloped screw conveyor returning dust into 42m3 hopper, white S-curved downward exhaust duct with arrow sign, damped ground fan, 8.98m 7-ringed stack, West 2x55kW compressor house, and exact-centered 4.0x6.0m 510kW electrical room).
    """
    complexes = BULK["unloadingComplexes"]

    for rm in complexes:
        dx_mod = rm["cadX"] - 3785.04
        hopper_cad_x = rm.get("hopperCenterX", 3781.04 + dx_mod)
        hopper_x, work_cy = local(hopper_cad_x, rm.get("cadY", 1526.70))
        wait_x, _ = local(rm.get("tipperWaitX", 3799.20 + dx_mod), 1526.70)
        rail_x0, _ = local(hopper_cad_x + 3.02, 1526.70)  # Stops right at East pit foundation!
        rail_x1, _ = local(rm.get("tipperRailMaxX", 3806.94 + dx_mod), 1526.70)
        south_y = local(rm["cadX"], rm.get("tipperSouthY", 1523.85))[1]
        north_y = local(rm["cadX"], rm.get("tipperNorthY", 1529.55))[1]
        half_gauge = rm.get("tipperRailGaugeM", 3.50) / 2.0  # 1.75m

        # ---------------------------------------------------------------------
        # 1. East-West Tipper Rail Runway (East of Pit: X = rail_x0 .. rail_x1)
        # ---------------------------------------------------------------------
        runway_len = rail_x1 - rail_x0
        runway_cx = (rail_x0 + rail_x1) / 2.0
        cube(target, f"{rm['id']}-runway-pad", (runway_len + 1.8, 12.6, 0.10), (runway_cx + 0.5, work_cy, -0.05), dark_mat, 0.02)
        for unit_tag, uy in (("south", south_y), ("north", north_y)):
            for r_side, r_dy in (("s", -half_gauge), ("n", half_gauge)):
                ry_pos = uy + r_dy
                cube(target, f"{rm['id']}-ew-plinth-{unit_tag}-{r_side}", (runway_len, 0.42, 0.10), (runway_cx, ry_pos, 0.02), dark_mat, 0.01)
                cube(target, f"{rm['id']}-ew-rail-{unit_tag}-{r_side}", (runway_len, 0.15, 0.14), (runway_cx, ry_pos, 0.10), yellow_mat, 0.01)
                # Wheel stops at West pit edge & East runway end
                cube(target, f"{rm['id']}-stop-w-{unit_tag}-{r_side}", (0.28, 0.38, 0.34), (rail_x0 + 0.05, ry_pos, 0.22), red_frame_mat, 0.02)
                cube(target, f"{rm['id']}-stop-e-{unit_tag}-{r_side}", (0.34, 0.40, 0.40), (rail_x1 + 0.12, ry_pos, 0.24), amber_mat, 0.02)
            # East open-sky gantry drop markings
            cube(target, f"{rm['id']}-wait-mark-w-{unit_tag}", (0.18, 4.2, 0.03), (wait_x - 3.4, uy, 0.02), yellow_mat)
            cube(target, f"{rm['id']}-wait-mark-e-{unit_tag}", (0.18, 4.2, 0.03), (wait_x + 3.4, uy, 0.02), yellow_mat)

        # ---------------------------------------------------------------------
        # 2. Unified 13.70m x 11.40m x 9.90m Dark Corrugated Semi-Enclosed Shed
        #    CAD X: 3778.19 .. 3791.89 + dx (hopper_x - 2.85 .. hopper_x + 10.85)
        # ---------------------------------------------------------------------
        shed_x0 = hopper_x - 2.85
        shed_x1 = hopper_x + 10.85
        shed_w = shed_x1 - shed_x0  # 13.70m
        shed_cx = (shed_x0 + shed_x1) / 2.0
        shed_d = 11.40
        shed_h = 9.75
        col_xs = (shed_x0, hopper_x + 2.85, hopper_x + 6.85, shed_x1)

        # 4 Bents of CAD White-Flange Red-Web Columns + Concrete Pedestals + Cyan Base Gussets
        for c_i, cx_col in enumerate(col_xs):
            for cy_col in (work_cy - shed_d / 2.0, work_cy + shed_d / 2.0):
                cube(target, f"{rm['id']}-col-ped-{c_i}-{cy_col:.1f}", (0.78, 0.78, 0.52), (cx_col, cy_col, 0.26), silver_mat, 0.02)
                cube(target, f"{rm['id']}-col-gusset-{c_i}-{cy_col:.1f}", (0.58, 0.42, 0.44), (cx_col, cy_col, 0.72), cyan_bag_mat, 0.01)
                cube(target, f"{rm['id']}-col-flange-{c_i}-{cy_col:.1f}", (0.36, 0.34, shed_h - 0.50), (cx_col, cy_col, (shed_h + 0.50) / 2.0), white_frame_mat, 0.01)
                cube(target, f"{rm['id']}-col-web-{c_i}-{cy_col:.1f}", (0.16, 0.38, shed_h - 0.54), (cx_col, cy_col, (shed_h + 0.50) / 2.0), red_frame_mat)

        # Red Horizontal Structural Girts at Z = 3.50m & Z = 6.50m (exact CAD A-A section detail!)
        for z_girt in (3.50, 6.50):
            cube(target, f"{rm['id']}-girt-n-{z_girt}", (shed_w, 0.18, 0.16), (shed_cx, work_cy + shed_d / 2.0 - 0.05, z_girt), red_frame_mat)
            cube(target, f"{rm['id']}-girt-s-{z_girt}", (shed_w, 0.16, 0.14), (shed_cx, work_cy - shed_d / 2.0 + 0.05, z_girt), red_frame_mat)

        # Dark-Grey Vertical-Corrugated Cladding: North Upper Wall + Lower Dado (with Z=1.05..4.65m Sightline Window to ELV!) + West Wall + Roof + South Lintel
        cube(target, f"{rm['id']}-wall-north-up", (shed_w, 0.20, shed_h - 4.75), (shed_cx, work_cy + shed_d / 2.0, (shed_h + 4.55) / 2.0), dark_shed_mat)
        cube(target, f"{rm['id']}-wall-north-low", (shed_w, 0.20, 1.00), (shed_cx, work_cy + shed_d / 2.0, 0.50), dark_shed_mat)
        for v_i in range(28):
            vx = shed_x0 + 0.25 + v_i * ((shed_w - 0.5) / 27.0)
            cube(target, f"{rm['id']}-rib-n-{v_i}", (0.12, 0.08, shed_h - 4.90), (vx, work_cy + shed_d / 2.0 - 0.12, (shed_h + 4.55) / 2.0), dark_shed_mat)
        cube(target, f"{rm['id']}-wall-west", (0.22, shed_d, shed_h - 0.3), (shed_x0, work_cy, shed_h / 2.0 + 0.1), dark_shed_mat)
        cube(target, f"{rm['id']}-wall-south-lintel", (shed_w, 0.20, 1.05), (shed_cx, work_cy - shed_d / 2.0, shed_h - 0.55), dark_shed_mat)
        # Roof & White/Red CAD Eave Trim
        cube(target, f"{rm['id']}-shed-roof", (shed_w + 0.45, shed_d + 0.45, 0.26), (shed_cx, work_cy, shed_h + 0.08), dark_shed_mat, 0.02)
        cube(target, f"{rm['id']}-eave-white-s", (shed_w + 0.55, 0.16, 0.22), (shed_cx, work_cy - shed_d / 2.0 - 0.20, shed_h + 0.12), white_frame_mat)
        cube(target, f"{rm['id']}-eave-red-s", (shed_w + 0.52, 0.12, 0.10), (shed_cx, work_cy - shed_d / 2.0 - 0.22, shed_h - 0.02), red_frame_mat)
        cube(target, f"{rm['id']}-eave-white-n", (shed_w + 0.55, 0.16, 0.22), (shed_cx, work_cy + shed_d / 2.0 + 0.20, shed_h + 0.12), white_frame_mat)
        cube(target, f"{rm['id']}-eave-white-e", (0.16, shed_d + 0.55, 0.22), (shed_x1 + 0.20, work_cy, shed_h + 0.12), white_frame_mat)

        # ---------------------------------------------------------------------
        # 3. Watertight Pit Deck Collar + 4-Sided Pyramidal 42m3 Hoppers + CAD *X71 Flanged Suction Hood + Continuous 23m Conveyor Gallery Bolted to ELV!
        # ---------------------------------------------------------------------
        pit_w = 5.60  # matches cutout [hopper_x - 2.80, hopper_x + 2.80]
        pit_d = 11.40
        pit_depth = 5.65
        ev_id = rm["elevatorId"]
        ex, ey = local(rm["elevatorCadX"], rm["elevatorCadY"])
        eh = rm["elevatorHeightM"]

        # Pit floor & retaining walls + CAD magenta inspection trim
        cube(target, f"{rm['id']}-pit-floor", (pit_w + 0.4, pit_d + 0.4, 0.28), (hopper_x, work_cy, -pit_depth), dark_mat)
        cube(target, f"{rm['id']}-pit-wall-w", (0.28, pit_d, pit_depth), (hopper_x - pit_w / 2.0, work_cy, -pit_depth / 2.0), dark_mat)
        cube(target, f"{rm['id']}-pit-wall-e", (0.28, pit_d, pit_depth), (hopper_x + pit_w / 2.0, work_cy, -pit_depth / 2.0), dark_mat)
        cube(target, f"{rm['id']}-pit-wall-s", (pit_w, 0.28, pit_depth), (hopper_x, work_cy - pit_d / 2.0, -pit_depth / 2.0), dark_mat)
        # Flush Steel Checker-Plate Pit Deck Frame eliminating ALL corner black voids around both 4.6m x 4.3m rectangular hopper mouths!
        cube(target, f"{rm['id']}-deck-strip-w", (0.56, pit_d, 0.14), (hopper_x - 2.55, work_cy, -0.05), steel_mat, 0.01)
        cube(target, f"{rm['id']}-deck-strip-e", (0.56, pit_d, 0.14), (hopper_x + 2.55, work_cy, -0.05), steel_mat, 0.01)
        cube(target, f"{rm['id']}-deck-strip-mid", (4.60, 1.48, 0.14), (hopper_x, work_cy, -0.05), steel_mat, 0.01)
        cube(target, f"{rm['id']}-deck-strip-s", (4.60, 0.74, 0.14), (hopper_x, south_y - 2.48, -0.05), steel_mat, 0.01)
        cube(target, f"{rm['id']}-deck-strip-n", (4.60, 0.74, 0.14), (hopper_x, north_y + 2.48, -0.05), steel_mat, 0.01)
        cube(target, f"{rm['id']}-pit-rim-magenta-s", (pit_w + 0.2, 0.18, 0.14), (hopper_x, work_cy - pit_d / 2.0 - 0.06, 0.04), pit_magenta_mat)
        cube(target, f"{rm['id']}-pit-rim-magenta-e", (0.18, pit_d, 0.14), (hopper_x + pit_w / 2.0 + 0.06, work_cy, 0.04), pit_magenta_mat)
        if sign_hopper_mat is not None:
            add_signboard(target, f"SIGN-HOPPER-{rm['id']}", width=3.8, height=0.88, loc=(hopper_x, work_cy - pit_d / 2.0 - 0.14, 0.62), sign_mat=sign_hopper_mat, facing="-Y", thickness=0.08)

        # Continuous 23.2m Underground Sloped Conveyor Casing (`卸料室至提升机通廊`: Z=-4.22m under South Hopper -> Z=-5.52m inside ELV Boot!)
        conv_y0 = south_y - 1.15
        conv_y1 = ey + 0.15
        conv_z0 = -4.22
        conv_z1 = -5.52
        ug_y0 = south_y - 1.40
        ug_y1 = ey + 1.65
        ug_len = ug_y1 - ug_y0
        ug_cy = (ug_y0 + ug_y1) / 2.0

        # Concrete Underground Conveyor Gallery Trough + Cyan Inspection LEDs
        cube(target, f"{rm['id']}-ug-floor", (2.90, ug_len, 0.28), (ex, ug_cy, -6.20), dark_mat)
        for wx_ug in (-1.36, 1.36):
            cube(target, f"{rm['id']}-ug-wall-{wx_ug:+.2f}", (0.24, ug_len, 6.18), (ex + wx_ug, ug_cy, -3.10), dark_mat)
            cube(target, f"{rm['id']}-ug-led-{wx_ug:+.2f}", (0.07, ug_len - 0.8, 0.09), (ex + wx_ug * 0.86, ug_cy, -1.55), cyan_bag_mat)

        # Heavy Flanged Enclosed Drag/Belt Conveyor Casing + Tail Drive Motor + Stiffener Frames every 2.0m
        rect_beam(target, f"{rm['id']}-ug-sloped-conveyor", (hopper_x, conv_y0, conv_z0), (ex, conv_y1, conv_z1), 1.46, 0.72, green_hood_mat)
        rect_beam(target, f"{rm['id']}-ug-sloped-cover", (hopper_x, conv_y0, conv_z0 + 0.40), (ex, conv_y1, conv_z1 + 0.40), 1.58, 0.12, white_frame_mat)
        cyl(target, f"{rm['id']}-ug-tail-motor", 0.30, 0.78, (hopper_x + 0.92, conv_y0 + 0.25, conv_z0), yellow_mat, 16)
        target.objects[-1].rotation_euler.y = math.radians(90)
        for st_i in range(11):
            u_st = st_i / 10.0
            sy_st = conv_y0 + (conv_y1 - conv_y0) * u_st
            sz_st = conv_z0 + (conv_z1 - conv_z0) * u_st
            cube(target, f"{rm['id']}-ug-flange-{st_i}", (1.66, 0.10, 0.88), (ex, sy_st, sz_st + 0.04), white_frame_mat)

        # Dual 42m3 Rectangular Pyramidal Hoppers + Cross-Grid Grating + Bolted Bottom Feeders + Watertight Flanged *X71 Suction Hoods!
        for unit_tag, uy in (("south", south_y), ("north", north_y)):
            # Heavy Rectangular Top Collar Rim + Cross-Grid Steel Bar Grating (flush at Z = 0.00m — zero cone poke-through!)
            cube(target, f"{rm['id']}- rim-w-{unit_tag}", (0.14, 4.44, 0.12), (hopper_x - 2.28, uy, 0.01), cyan_bag_mat)
            cube(target, f"{rm['id']}-rim-e-{unit_tag}", (0.14, 4.44, 0.12), (hopper_x + 2.28, uy, 0.01), cyan_bag_mat)
            for gx_off in (-1.68, -0.84, 0.0, 0.84, 1.68):
                cube(target, f"{rm['id']}-grate-ns-{unit_tag}-{gx_off:+.2f}", (0.07, 4.28, 0.07), (hopper_x + gx_off, uy, 0.01), silver_mat)
            for gy_off in (-1.60, -0.80, 0.0, 0.80, 1.60):
                cube(target, f"{rm['id']}-grate-ew-{unit_tag}-{gy_off:+.2f}", (4.50, 0.06, 0.06), (hopper_x, uy + gy_off, -0.01), silver_mat)

            # Crisp White 2-Tier Safety Handrails around hopper mouth (Z = 0.08..1.46m; East side open for tilting container!)
            for hy_rail in (uy - 2.22, uy + 2.22):
                cube(target, f"{rm['id']}-hr-top-{unit_tag}-{hy_rail:.1f}", (4.9, 0.07, 0.07), (hopper_x, hy_rail, 1.46), white_frame_mat)
                cube(target, f"{rm['id']}-hr-mid-{unit_tag}-{hy_rail:.1f}", (4.9, 0.06, 0.06), (hopper_x, hy_rail, 0.92), white_frame_mat)
                for hpx in (-2.35, -1.15, 0.0, 1.15, 2.35):
                    cube(target, f"{rm['id']}-hr-post-{unit_tag}-{hy_rail:.1f}-{hpx:+.1f}", (0.07, 0.07, 1.42), (hopper_x + hpx, hy_rail, 0.76), white_frame_mat)

            # TRUE 4-Sided Rectangular Pyramidal Hollow 42m3 Steel Hopper (4.56m x 4.28m at Z=-0.04m -> 1.06m x 1.06m at Z=-3.05m!)
            open_rect_pyramid(
                target,
                f"{rm['id']}-hopper42-{unit_tag}",
                w_bot=1.06,
                d_bot=1.06,
                w_top=4.56,
                d_top=4.28,
                z_bot=-3.05,
                z_top=-0.04,
                wall_t=0.11,
                cx=hopper_x,
                cy=uy,
                outer_mat=white_frame_mat,
                inner_mat=dark_mat,
            )
            # External horizontal channel stiffener belts on pyramidal hopper
            for z_belt, sc_b in ((-1.02, 0.68), (-2.04, 0.36)):
                bw_x = 1.06 + (4.56 - 1.06) * sc_b + 0.16
                bw_y = 1.06 + (4.28 - 1.06) * sc_b + 0.16
                cube(target, f"{rm['id']}-h42-rib-w-{unit_tag}-{z_belt}", (0.10, bw_y, 0.12), (hopper_x - bw_x / 2.0, uy, z_belt), cyan_bag_mat)
                cube(target, f"{rm['id']}-h42-rib-e-{unit_tag}-{z_belt}", (0.10, bw_y, 0.12), (hopper_x + bw_x / 2.0, uy, z_belt), cyan_bag_mat)
                cube(target, f"{rm['id']}-h42-rib-s-{unit_tag}-{z_belt}", (bw_x, 0.10, 0.12), (hopper_x, uy - bw_y / 2.0, z_belt), cyan_bag_mat)
                cube(target, f"{rm['id']}-h42-rib-n-{unit_tag}-{z_belt}", (bw_x, 0.10, 0.12), (hopper_x, uy + bw_y / 2.0, z_belt), cyan_bag_mat)

            # Watertight Bottom Discharge Train: Flange -> Pneumatic Slide Gate -> Motorized Rotary Star-Feeder -> Saddle Chute Bolted ONTO Conveyor!
            u_conv = (uy - conv_y0) / (conv_y1 - conv_y0)
            z_conv_here = conv_z0 + (conv_z1 - conv_z0) * u_conv + 0.36
            cube(target, f"{rm['id']}-h42-bot-flange-{unit_tag}", (1.26, 1.26, 0.10), (hopper_x, uy, -3.09), white_frame_mat)
            cube(target, f"{rm['id']}-feeder-gate-{unit_tag}", (1.18, 1.18, 0.24), (hopper_x, uy, -3.26), green_hood_mat, 0.02)
            cyl(target, f"{rm['id']}-gate-actuator-{unit_tag}", 0.11, 0.82, (hopper_x + 0.85, uy, -3.26), silver_mat, 12)
            target.objects[-1].rotation_euler.y = math.radians(90)
            cyl(target, f"{rm['id']}-feeder-valve-{unit_tag}", 0.42, 0.48, (hopper_x, uy, -3.62), yellow_mat, 20)
            cyl(target, f"{rm['id']}-feeder-motor-{unit_tag}", 0.22, 0.62, (hopper_x - 0.62, uy, -3.62), cyan_bag_mat, 14)
            target.objects[-1].rotation_euler.y = math.radians(90)
            drop_top_z = -3.84
            drop_h = max(0.32, drop_top_z - z_conv_here + 0.18)
            cube(target, f"{rm['id']}-chute-drop-{unit_tag}", (1.02, 1.02, drop_h), (hopper_x, uy, drop_top_z - drop_h / 2.0), white_frame_mat, 0.01)
            cube(target, f"{rm['id']}-chute-saddle-{unit_tag}", (1.36, 1.24, 0.14), (hopper_x, uy, z_conv_here + 0.05), yellow_mat)

            # Watertight CAD *X71 High-Mounted Flared Sheet-Metal Suction Hood + Hanger Rods + Flanged Cross-Wall Trunk Mated Flush to Baghouse!
            # Cross-wall flanged rectangular duct from Baghouse East wall (hopper_x - 4.30) through Shed West wall (hopper_x - 2.85) into Hood!
            cube(target, f"{rm['id']}-cross-duct-{unit_tag}", (2.35, 1.96, 1.84), (hopper_x - 3.32, uy, 6.42), white_frame_mat, 0.02)
            for fl_x in (hopper_x - 4.28, hopper_x - 2.85, hopper_x - 2.18):
                cube(target, f"{rm['id']}-duct-flange-{unit_tag}-{fl_x:.2f}", (0.10, 2.14, 2.02), (fl_x, uy, 6.42), cyan_bag_mat)
            # Solid flared intake plenum + beveled suction mouth (Z = +5.46m .. +7.36m, 100% enclosed sides, zero plank gaps!)
            cube(target, f"{rm['id']}-hood-plenum-{unit_tag}", (1.15, 2.38, 1.88), (hopper_x - 1.65, uy, 6.42), white_frame_mat, 0.02)
            cube(target, f"{rm['id']}-hood-canopy-ext-{unit_tag}", (1.05, 2.46, 0.18), (hopper_x - 0.65, uy, 7.28), white_frame_mat, 0.02)
            for hcy in (-1.16, 1.16):
                # Solid triangular side gusset plate closing the flared hood side completely
                rect_beam(target, f"{rm['id']}-hood-sideplate-{unit_tag}-{hcy:+.2f}", (hopper_x - 1.15, uy + hcy, 5.95), (hopper_x - 0.22, uy + hcy, 7.15), 0.12, 0.95, white_frame_mat)
            rect_beam(target, f"{rm['id']}-hood-louver-{unit_tag}", (hopper_x - 1.12, uy, 5.56), (hopper_x - 0.22, uy, 7.22), 2.24, 0.10, dark_mat)
            for hrx in (hopper_x - 1.75, hopper_x - 0.55):
                for hry in (uy - 1.05, uy + 1.05):
                    cyl(target, f"{rm['id']}-hood-hanger-{unit_tag}-{hrx:.1f}-{hry:.1f}", 0.035, 2.35, (hrx, hry, 8.50), red_frame_mat, 10)

        # Unbroken Open-Grating Conveyor Skylight Trench + Gantry Rail Portal Bridge + Above-Ground ELV Boot Transition Doghouse!
        _, g_north_y = local(rm["cadX"], BULK["craneRunway"]["northRailY"])
        trench_y_start = work_cy + shed_d / 2.0
        trench_y_end = ey - 1.55  # Reaches 100% FLUSH to ELV concrete boot pit collar (ZERO asphalt gap!)
        for seg_tag, sy_a, sy_b in (("south-span", trench_y_start, g_north_y - 0.72), ("north-span", g_north_y + 0.72, trench_y_end)):
            if sy_b - sy_a > 0.4:
                seg_l = sy_b - sy_a
                seg_cy = (sy_a + sy_b) / 2.0
                for cur_dx in (-1.38, 1.38):
                    cube(target, f"{rm['id']}-ug-curb-{seg_tag}-{cur_dx:+.2f}", (0.22, seg_l + 0.1, 0.18), (ex + cur_dx, seg_cy, 0.06), amber_mat, 0.02)
                    # Low yellow safety guardrails along open conveyor gallery trench
                    cube(target, f"{rm['id']}-ug-rail-{seg_tag}-{cur_dx:+.2f}", (0.06, seg_l, 0.06), (ex + cur_dx, seg_cy, 0.82), yellow_mat)
                    for r_post_y in (sy_a + 0.25, seg_cy, sy_b - 0.25):
                        cube(target, f"{rm['id']}-ug-rpost-{seg_tag}-{cur_dx:+.2f}-{r_post_y:.1f}", (0.06, 0.06, 0.78), (ex + cur_dx, r_post_y, 0.44), yellow_mat)
                n_bars = max(3, int(seg_l / 0.55))
                for b_i in range(n_bars + 1):
                    by_bar = sy_a + 0.18 + b_i * ((seg_l - 0.36) / max(1, n_bars))
                    cube(target, f"{rm['id']}-ug-grate-{seg_tag}-{b_i}", (2.56, 0.10, 0.07), (ex, by_bar, 0.01), silver_mat)
                for lx_bar in (-0.85, 0.0, 0.85):
                    cube(target, f"{rm['id']}-ug-lbar-{seg_tag}-{lx_bar:+.2f}", (0.08, seg_l, 0.06), (ex + lx_bar, seg_cy, -0.01), silver_mat)

        # Heavy Bolted Elevator Boot Inlet Transition Housing (`斗提机进料密封靴座罩` + Dedusting Vent Pipe locking gallery onto ELV-01..04!)
        cube(target, f"{ev_id}-boot-inlet-collar", (3.65, 3.55, 0.26), (ex, ey, 0.08), amber_mat, 0.02)
        rect_beam(target, f"{ev_id}-boot-doghouse", (ex, ey - 2.95, 0.15), (ex, ey - 0.55, 1.55), 1.72, 1.35, green_hood_mat)
        rect_beam(target, f"{ev_id}-boot-doghouse-cap", (ex, ey - 2.95, 0.88), (ex, ey - 0.55, 2.28), 1.84, 0.14, white_frame_mat)
        cube(target, f"{ev_id}-boot-throat-box", (2.35, 1.25, 2.65), (ex, ey - 0.85, 1.25), white_frame_mat, 0.03)
        flanged_pipe(target, f"{ev_id}-boot-vent-pipe", (ex - 0.65, ey - 1.15, 2.25), (ex - 0.82, ey - 0.55, 4.85), 0.16, cyan_bag_mat, white_frame_mat, n_flanges=3)

        # ---------------------------------------------------------------------
        # 4. Outdoor Dual Parallel Cyan High-Frame Pulse-Jet Baghouse + Connected 13-deg Tubular Screw Return + Connected S-Duct/Fan/Stack!
        # ---------------------------------------------------------------------
        dc_x = hopper_x - 8.55
        for unit_tag, uy in (("south", south_y), ("north", north_y)):
            # 3 White/Red Steel Support Bents + Red X-Bracing (Z = 0..5.18m)
            for lx_d in (-3.85, 0.0, 3.85):
                for ly_d in (-1.35, 1.35):
                    cube(target, f"{rm['id']}-dc-ped-{unit_tag}-{lx_d:+.1f}-{ly_d:+.1f}", (0.58, 0.58, 0.44), (dc_x + lx_d, uy + ly_d, 0.22), white_frame_mat, 0.01)
                    cube(target, f"{rm['id']}-dc-leg-{unit_tag}-{lx_d:+.1f}-{ly_d:+.1f}", (0.24, 0.24, 4.90), (dc_x + lx_d, uy + ly_d, 2.72), red_frame_mat)
            for bx_a, bx_b in ((-3.85, 0.0), (0.0, 3.85)):
                for ly_b in (-1.35, 1.35):
                    beam(target, f"{rm['id']}-dc-xbrace1-{unit_tag}-{bx_a}-{ly_b}", (dc_x + bx_a, uy + ly_b, 1.65), (dc_x + bx_b, uy + ly_b, 4.95), 0.10, red_frame_mat)
                    beam(target, f"{rm['id']}-dc-xbrace2-{unit_tag}-{bx_a}-{ly_b}", (dc_x + bx_b, uy + ly_b, 1.65), (dc_x + bx_a, uy + ly_b, 4.95), 0.10, red_frame_mat)

            # Cyan Ribbed Rectangular Baghouse Chamber (8.50m x 2.95m x 3.18m, Z = 5.18..8.36m)
            cube(target, f"{rm['id']}-dc-body-{unit_tag}", (8.50, 2.95, 3.18), (dc_x, uy, 6.77), cyan_bag_mat, 0.03)
            cube(target, f"{rm['id']}-dc-collar-low-{unit_tag}", (8.70, 3.10, 0.18), (dc_x, uy, 5.18), white_frame_mat)
            cube(target, f"{rm['id']}-dc-collar-up-{unit_tag}", (8.75, 3.15, 0.22), (dc_x, uy, 8.40), white_frame_mat)
            for r_i in range(15):
                rx_rib = dc_x - 3.95 + r_i * (7.90 / 14.0)
                for ry_rib in (-1.50, 1.50):
                    cube(target, f"{rm['id']}-dc-rib-{unit_tag}-{r_i}-{ry_rib:+.1f}", (0.10, 0.08, 3.05), (rx_rib, uy + ry_rib, 6.77), cyan_bag_mat)

            # Cyan Rooftop Guardrails (Z = 8.5..9.45m) + Red Pulse Air Manifold Header + 7 White Pulse Valves
            for ry_gr in (-1.48, 1.48):
                cube(target, f"{rm['id']}-dc-gr-top-{unit_tag}-{ry_gr:+.1f}", (8.6, 0.06, 0.06), (dc_x, uy + ry_gr, 9.42), cyan_bag_mat)
                cube(target, f"{rm['id']}-dc-gr-mid-{unit_tag}-{ry_gr:+.1f}", (8.6, 0.05, 0.05), (dc_x, uy + ry_gr, 8.98), cyan_bag_mat)
                for gpx in (-4.2, -2.1, 0.0, 2.1, 4.2):
                    cube(target, f"{rm['id']}-dc-gr-p-{unit_tag}-{ry_gr:+.1f}-{gpx:+.1f}", (0.06, 0.06, 0.92), (dc_x + gpx, uy + ry_gr, 8.98), cyan_bag_mat)
            manifold = cyl(target, f"{rm['id']}-dc-air-header-{unit_tag}", 0.14, 8.2, (dc_x, uy - 0.95, 8.75), red_frame_mat, 16)
            manifold.rotation_euler.y = math.radians(90)
            for pv_i in range(7):
                pvx = dc_x - 3.45 + pv_i * 1.15
                cyl(target, f"{rm['id']}-dc-pval-{unit_tag}-{pv_i}", 0.12, 0.36, (pvx, uy - 0.95, 8.98), white_frame_mat, 12)

            # 100% Connected 13-deg Tubular Green Dust-Return Screw Conveyor (`螺旋回灰输送机`: Baghouse Hoppers -> Star Valves -> Screw Tube -> 90-deg Drop INTO 42m3 Hopper!)
            sc_x0, sc_z0 = dc_x - 2.65, 2.58
            sc_x1, sc_z1 = hopper_x - 1.62, 0.96
            flanged_pipe(target, f"{rm['id']}-green-screw-{unit_tag}", (sc_x0, uy, sc_z0), (sc_x1, uy, sc_z1), 0.22, green_hood_mat, white_frame_mat, n_flanges=5)
            # West Tail Support Stand + Bolted Reducer Gearbox + Drive Motor (ZERO gap!)
            cube(target, f"{rm['id']}-screw-tail-ped-{unit_tag}", (0.52, 0.52, 0.36), (sc_x0 - 0.15, uy, 0.18), white_frame_mat, 0.01)
            cube(target, f"{rm['id']}-screw-tail-leg-{unit_tag}", (0.18, 0.18, sc_z0 - 0.25), (sc_x0 - 0.15, uy, (sc_z0 + 0.25) / 2.0), red_frame_mat)
            cube(target, f"{rm['id']}-screw-gearbox-{unit_tag}", (0.38, 0.42, 0.42), (sc_x0 - 0.18, uy, sc_z0 + 0.03), dark_mat, 0.02)
            cyl(target, f"{rm['id']}-screw-motor-{unit_tag}", 0.22, 0.64, (sc_x0 - 0.66, uy, sc_z0 + 0.06), white_frame_mat, 16)
            target.objects[-1].rotation_euler.y = math.radians(90)

            # Dual Lower White Pyramidal Ash Hoppers + Motorized Rotary Star-Valves + Vertical Drop Necks Bolted SOLIDLY into Green Screw Tube!
            for h_dx in (-1.95, 1.95):
                hx_ash = dc_x + h_dx
                u_sc = (hx_ash - sc_x0) / (sc_x1 - sc_x0)
                z_sc_here = sc_z0 + (sc_z1 - sc_z0) * u_sc
                open_rect_pyramid(
                    target,
                    f"{rm['id']}-dc-ash-hopper-{unit_tag}-{h_dx:+.1f}",
                    w_bot=0.58,
                    d_bot=0.58,
                    w_top=3.92,
                    d_top=2.82,
                    z_bot=2.92,
                    z_top=5.14,
                    wall_t=0.06,
                    cx=hx_ash,
                    cy=uy,
                    outer_mat=white_frame_mat,
                    inner_mat=dark_mat,
                )
                cube(target, f"{rm['id']}-dc-hflange-{unit_tag}-{h_dx:+.1f}", (0.74, 0.74, 0.08), (hx_ash, uy, 2.90), cyan_bag_mat)
                cyl(target, f"{rm['id']}-dc-starvalve-{unit_tag}-{h_dx:+.1f}", 0.28, 0.34, (hx_ash, uy, 2.70), yellow_mat, 18)
                cyl(target, f"{rm['id']}-dc-svmotor-{unit_tag}-{h_dx:+.1f}", 0.14, 0.42, (hx_ash, uy - 0.36, 2.70), cyan_bag_mat, 12)
                target.objects[-1].rotation_euler.x = math.radians(90)
                flanged_pipe(target, f"{rm['id']}-dc-dropneck-{unit_tag}-{h_dx:+.1f}", (hx_ash, uy, 2.55), (hx_ash, uy, z_sc_here), 0.17, white_frame_mat, cyan_bag_mat, n_flanges=2)

            # Wall-Penetration Seal Collar + 90-deg Downward Return Chute Dropping Directly INTO the 42m3 Pyramidal Hopper!
            cube(target, f"{rm['id']}-screw-wall-seal-{unit_tag}", (0.14, 0.68, 0.68), (shed_x0, uy, sc_z1 + 0.22), white_frame_mat)
            cyl(target, f"{rm['id']}-screw-head-elbow-{unit_tag}", 0.25, 0.44, (sc_x1 + 0.06, uy, sc_z1), green_hood_mat, 18)
            flanged_pipe(target, f"{rm['id']}-screw-return-drop-{unit_tag}", (sc_x1 + 0.06, uy, sc_z1 + 0.08), (sc_x1 + 0.06, uy, -0.58), 0.18, green_hood_mat, white_frame_mat, n_flanges=3)

            # 100% Connected Clean-Air S-Duct -> Flexible Canvas Joint -> Centrifugal Fan -> Discharge Breeching -> 8.98m 7-Ringed Stack!
            duct_x = dc_x - 5.05
            fan_x = dc_x - 6.72
            stack_x = dc_x - 6.72
            stack_y = uy - 1.38
            # Top outlet plenum bolted flush to Baghouse West upper clean-air chamber
            cube(target, f"{rm['id']}-sduct-in-flange-{unit_tag}", (0.10, 1.24, 1.24), (dc_x - 4.26, uy, 7.52), white_frame_mat)
            cube(target, f"{rm['id']}-sduct-top-{unit_tag}", (1.36, 1.06, 1.06), (dc_x - 4.88, uy, 7.52), white_frame_mat, 0.04)
            cube(target, f"{rm['id']}-sduct-vert-{unit_tag}", (1.02, 1.02, 6.22), (duct_x, uy, 4.46), white_frame_mat, 0.03)
            for z_fl_s in (2.8, 4.5, 6.1):
                cube(target, f"{rm['id']}-sduct-vfl-{unit_tag}-{z_fl_s}", (1.16, 1.16, 0.07), (duct_x, uy, z_fl_s), cyan_bag_mat)
            # Bottom elbow + green flexible canvas collar bolted straight into East axial eye of Centrifugal Fan!
            cube(target, f"{rm['id']}-sduct-bot-{unit_tag}", (1.35, 1.00, 0.98), (duct_x - 0.42, uy, 1.40), white_frame_mat, 0.04)
            cyl(target, f"{rm['id']}-fan-canvas-joint-{unit_tag}", 0.48, 0.36, (fan_x + 0.72, uy, 1.40), green_hood_mat, 20)
            target.objects[-1].rotation_euler.y = math.radians(90)
            if sign_exhaust_mat is not None and unit_tag == "south":
                add_signboard(target, f"SIGN-EXH-{rm['id']}", width=0.72, height=1.35, loc=(duct_x, uy - 0.56, 4.75), sign_mat=sign_exhaust_mat, facing="-Y", thickness=0.04)

            # Shared Concrete Inertia Base + Centrifugal Volute Fan + West Shaft Motor + Tangential Breeching Duct INTO 8.98m Stack!
            cube(target, f"{rm['id']}-fan-pad-{unit_tag}", (2.65, 2.85, 0.42), (fan_x - 0.15, uy - 0.52, 0.21), white_frame_mat, 0.02)
            cube(target, f"{rm['id']}-fan-dampers-{unit_tag}", (2.45, 1.55, 0.12), (fan_x - 0.15, uy, 0.46), green_hood_mat)
            cyl(target, f"{rm['id']}-fan-scroll-{unit_tag}", 0.84, 0.76, (fan_x + 0.16, uy, 1.40), white_frame_mat, 24)
            target.objects[-1].rotation_euler.y = math.radians(90)
            cube(target, f"{rm['id']}-fan-ped-{unit_tag}", (0.95, 0.95, 0.65), (fan_x - 0.65, uy, 0.82), silver_mat, 0.02)
            cyl(target, f"{rm['id']}-fan-motor-{unit_tag}", 0.36, 0.82, (fan_x - 0.85, uy, 1.34), cyan_bag_mat, 18)
            target.objects[-1].rotation_euler.y = math.radians(90)
            # Tangential rectangular breeching duct connecting fan scroll side-outlet directly into exhaust stack base!
            cube(target, f"{rm['id']}-fan-breeching-{unit_tag}", (0.78, 1.15, 0.86), (fan_x + 0.10, uy - 0.86, 1.72), white_frame_mat, 0.03)
            cube(target, f"{rm['id']}-stack-flange-in-{unit_tag}", (0.92, 0.12, 0.98), (stack_x, stack_y + 0.44, 1.72), cyan_bag_mat)

            cyl(target, f"{rm['id']}-stack-shaft-{unit_tag}", 0.44, 8.65, (stack_x, stack_y, 4.68), white_frame_mat, 24)
            cyl(target, f"{rm['id']}-stack-base-{unit_tag}", 0.56, 0.95, (stack_x, stack_y, 0.88), silver_mat, 24)
            for z_ring in (1.6, 2.8, 4.0, 5.2, 6.4, 7.6, 8.7):
                cyl(target, f"{rm['id']}-stack-ring-{unit_tag}-{z_ring}", 0.52, 0.08, (stack_x, stack_y, z_ring), white_frame_mat, 24)
            cone(target, f"{rm['id']}-stack-cap-{unit_tag}", 0.64, 0.16, 0.28, (stack_x, stack_y, 9.12), white_frame_mat, 20)
            cube(target, f"{rm['id']}-stack-ladder-{unit_tag}", (0.08, 0.32, 8.2), (stack_x, stack_y - 0.48, 4.6), red_frame_mat)

        # ---------------------------------------------------------------------
        # 5. West 2x55kW Air Compressor Room + Exact-Centered 4.0x6.0m 510kW Electrical Room
        # ---------------------------------------------------------------------
        comp_x = hopper_x - 19.2
        cube(target, f"{rm['id']}-compressor-room", (6.8, 9.6, 4.5), (comp_x, work_cy, 2.25), steel_mat, 0.05)
        cube(target, f"{rm['id']}-compressor-trim", (7.0, 9.8, 0.22), (comp_x, work_cy, 4.6), cyan_bag_mat)
        for tank_dy in (-1.5, 1.5):
            cyl(target, f"{rm['id']}-air-tank-{tank_dy}", 0.76, 3.8, (comp_x + 4.1, work_cy + tank_dy, 1.95), cyan_bag_mat, 22)
        # Compressed air supply header pipe connecting Air Receiver Tanks -> Baghouse Red Pulse Manifolds!
        flanged_pipe(target, f"{rm['id']}-comp-air-main", (comp_x + 4.1, work_cy, 3.65), (dc_x, north_y - 0.95, 8.75), 0.09, red_frame_mat, white_frame_mat, n_flanges=4)

        # Exact CAD centered 4.0m x 6.0m white Electrical Room (NO +5.5m road-blocking offset!)
        el_x, el_y = local(rm["electricalCadX"], rm["electricalCadY"])
        cube(target, f"{rm['id']}-elec-room", (4.0, 6.0, 3.9), (el_x, el_y, 1.95), white_frame_mat, 0.04)
        cube(target, f"{rm['id']}-elec-roof", (4.2, 6.2, 0.22), (el_x, el_y, 4.00), red_frame_mat, 0.02)

        # ---------------------------------------------------------------------
        # 6. 40m Steel Lattice Bucket Elevator Tower + Top Discharge Chute Bolted into 7-deg Air Slide!
        # ---------------------------------------------------------------------
        mod_is_cement = rm["material"] == "cement"
        elv_top_h = 38.8 if mod_is_cement else 40.5
        cube(target, f"{ev_id}-boot-pit", (3.6, 3.4, 5.8), (ex, ey, -2.9), dark_mat)
        cube(target, f"{ev_id}-casing-w", (1.20, 1.55, elv_top_h + 2.0), (ex - 0.82, ey, (elv_top_h - 2.8) / 2.0), silver_mat, 0.03)
        cube(target, f"{ev_id}-casing-e", (1.20, 1.55, elv_top_h + 2.0), (ex + 0.82, ey, (elv_top_h - 2.8) / 2.0), silver_mat, 0.03)
        tower_hx, tower_hy = 1.90, 1.60
        for cx_s in (-tower_hx, tower_hx):
            for cy_s in (-tower_hy, tower_hy):
                cube(target, f"{ev_id}-col-{cx_s:+.1f}-{cy_s:+.1f}", (0.28, 0.28, elv_top_h), (ex + cx_s, ey + cy_s, elv_top_h / 2.0), red_frame_mat)
        for z_lvl in range(4, int(elv_top_h) - 2, 4):
            z0, z1 = float(z_lvl), float(z_lvl + 4)
            for side_y in (-tower_hy, tower_hy):
                beam(target, f"{ev_id}-xbrace-1-{z_lvl}-{side_y:+.1f}", (ex - tower_hx, ey + side_y, z0), (ex + tower_hx, ey + side_y, z1), 0.13, yellow_mat)
                beam(target, f"{ev_id}-xbrace-2-{z_lvl}-{side_y:+.1f}", (ex + tower_hx, ey + side_y, z0), (ex - tower_hx, ey + side_y, z1), 0.13, yellow_mat)
        for z_plat in (12.0, 24.0, 34.5):
            cube(target, f"{ev_id}-platform-{z_plat}", (4.6, 4.0, 0.18), (ex, ey, z_plat), dark_mat, 0.02)
            cube(target, f"{ev_id}-plat-rail-{z_plat}", (4.7, 4.1, 0.10), (ex, ey, z_plat + 1.05), yellow_mat)
        cube(target, f"{ev_id}-drive-house", (5.0, 4.6, 3.4), (ex, ey, elv_top_h + 1.2), steel_mat, 0.06)
        cube(target, f"{ev_id}-drive-trim", (5.2, 4.8, 0.28), (ex, ey, elv_top_h + 2.95), cyan_bag_mat)
        # Top Enclosed Discharge Head Chute physically connecting ELV Drive House into 7.0-deg Air Slide Feed Trough!
        rect_beam(target, f"{ev_id}-head-chute", (ex, ey + 0.65, elv_top_h + 1.15), (ex, ey + 1.55, elv_top_h - 0.10), 1.08, 0.92, white_frame_mat)


def build_tipper_and_containers(
    col_eq,
    tilter_red_mat,
    tilter_blue_mat,
    tilter_yellow_mat,
    container_cyan_mat,
    container_rust_mat,
    container_inner_mat,
    white_mark_mat,
    led_red_glow,
    crane_orange,
    crane_yellow,
    dark_mat,
    silver_mat,
    glass_mat,
):
    """Build 1:1 CAD A-A剖面图 Mobile Container Tilter Trolley & Cyan 20ft Bulk Container:
    - `mobile-tipper-frame-v4` (anchor (0,0,0)):
      CAD *X588 red low-profile scissor/truss 3-axle 6-wheel rail trolley (gauge 3.50m, white-rimmed wheels at wx = -1.95, 0, +1.95, front hinge pedestals at (-3.029, +-1.34, 1.76m)).
    - `mobile-tipper-cradle-v4` (anchor (-3.029, 0.0, 1.76)):
      Pivots around West-lower front hinge (-3.029, 0.0, 1.76), tilting forward & downward (+75 deg normal, +90 deg max) over the 42m3 hopper!
    - `mobile-tipper-claws-v5` (anchor (-3.029, 0.0, 1.76)):
      Compact hydraulic door-latch unpinning & opener arms at the West (-X) discharge end.
    - `bulk-container-v4` (anchor (0,0,0)):
      CAD cyan vertical-corrugated 20ft bulk container with white frame/corner castings, 14 bottom steel ribs, closed East (+X) rear wall, and West (-X) discharge mouth + articulated `door-l-v5` / `door-r-v5`!
    """
    # -------------------------------------------------------------------------
    # 1. Heavy Industrial Mobile Container Tilter Undercarriage & Open-Top U-Portal (`mobile-tipper-frame-v4`)
    #    Fuses pre-V6.2 industrial detail (South dual-column hydraulic pipe manifold + PLC cabinet,
    #    North A-frame outriggers with #1C5D99 blue bolted gusset plates + blue hydraulic pump station,
    #    twin telescopic lift cylinders, and 3-axle CAD scissor rail bogies) with CAD West-lower pivot!
    # -------------------------------------------------------------------------
    tipper_frame = [
        # Heavy longitudinal runner sill girders riding on Y = +-1.75m (exact 3.50m CAD gauge)
        cube(col_eq, "trolley-wheel-beam-s", (6.20, 0.42, 0.38), (0.0, -1.75, 0.62), tilter_red_mat, 0.03),
        cube(col_eq, "trolley-wheel-beam-n", (6.20, 0.44, 0.40), (0.0, 1.75, 0.62), tilter_red_mat, 0.03),
        # Upper chassis bed sills at Z = 1.54m + heavy cross-tie girders
        cube(col_eq, "trolley-bed-s", (6.28, 0.36, 0.26), (0.0, -1.48, 1.54), tilter_red_mat, 0.02),
        cube(col_eq, "trolley-bed-n", (6.28, 0.36, 0.26), (0.0, 1.48, 1.54), tilter_red_mat, 0.02),
        cube(col_eq, "trolley-cross-w", (0.42, 3.68, 0.28), (-2.85, 0.0, 1.50), dark_mat, 0.02),
        cube(col_eq, "trolley-cross-m", (0.40, 3.68, 0.28), (0.0, 0.0, 0.64), dark_mat, 0.02),
        cube(col_eq, "trolley-cross-e", (0.44, 3.68, 0.30), (2.92, 0.0, 1.50), dark_mat, 0.02),

        # West-lower Heavy Engineering-Blue (#1C5D99) Trunnion Bearing Pedestals at (-3.029, +-1.48, 1.76m)
        cube(col_eq, "trolley-hinge-ped-s", (0.64, 0.44, 0.56), (-3.029, -1.48, 1.68), tilter_blue_mat, 0.03),
        cube(col_eq, "trolley-hinge-ped-n", (0.64, 0.44, 0.56), (-3.029, 1.48, 1.68), tilter_blue_mat, 0.03),

        # South (-Y = -1.78m) Dual-Column Hydraulic Control Tower (open top & open West for zero-clip crane drop & 75-deg tilt!)
        cube(col_eq, "gantry-left-col-front", (0.34, 0.34, 3.45), (-0.65, -1.80, 2.32), tilter_red_mat, 0.02),
        cube(col_eq, "gantry-left-col-rear", (0.34, 0.34, 3.45), (0.85, -1.80, 2.32), tilter_red_mat, 0.02),
        cube(col_eq, "gantry-left-top-cap", (1.92, 0.40, 0.30), (0.10, -1.80, 4.10), tilter_red_mat, 0.02),
        cube(col_eq, "gantry-left-rung-1", (1.46, 0.26, 0.20), (0.10, -1.80, 1.65), tilter_red_mat, 0.01),
        cube(col_eq, "gantry-left-rung-2", (1.46, 0.26, 0.20), (0.10, -1.80, 2.55), tilter_red_mat, 0.01),
        cube(col_eq, "gantry-left-rung-3", (1.46, 0.26, 0.20), (0.10, -1.80, 3.45), tilter_red_mat, 0.01),
        beam(col_eq, "gantry-left-rear-brace", (2.68, -1.80, 0.78), (0.85, -1.80, 3.85), 0.24, tilter_red_mat),
        cube(col_eq, "gantry-left-gusset-top", (0.68, 0.12, 0.48), (0.85, -1.94, 3.72), tilter_blue_mat, 0.01),
        # Stainless PLC electrical control cabinet + high-brightness red warning strobe lamp
        cube(col_eq, "gantry-left-ctrl-box", (0.56, 0.28, 0.72), (-0.72, -2.04, 2.25), silver_mat, 0.02),
        cyl(col_eq, "gantry-left-red-lamp", 0.09, 0.20, (-0.72, -2.08, 2.78), led_red_glow, 16),

        # North (+Y = +1.82m) Wide-Stance A-Frame Outrigger + Bolted #1C5D99 Blue Gusset Plates + Hydraulic Power Pack Station!
        cube(col_eq, "gantry-right-col-main", (0.38, 0.38, 3.55), (0.15, 1.80, 2.38), tilter_red_mat, 0.02),
        cube(col_eq, "gantry-right-col-rear", (0.34, 0.34, 3.35), (1.15, 1.80, 2.28), tilter_red_mat, 0.02),
        cube(col_eq, "gantry-right-top-cap", (1.68, 0.42, 0.30), (0.65, 1.80, 4.12), tilter_red_mat, 0.02),
        beam(col_eq, "gantry-right-a-leg-w", (0.10, 1.86, 3.65), (-2.35, 1.98, 0.76), 0.28, tilter_red_mat),
        beam(col_eq, "gantry-right-a-leg-e", (0.95, 1.86, 3.65), (2.75, 1.98, 0.76), 0.28, tilter_red_mat),
        beam(col_eq, "gantry-right-a-tie", (-1.25, 1.92, 2.08), (1.85, 1.92, 2.08), 0.22, tilter_red_mat),
        cube(col_eq, "gantry-right-outrigger-base", (5.35, 0.40, 0.32), (0.20, 1.98, 0.64), tilter_red_mat, 0.02),
        cube(col_eq, "gantry-right-gusset-top", (0.82, 0.14, 0.56), (0.45, 1.95, 3.62), tilter_blue_mat, 0.02),
        cube(col_eq, "gantry-right-gusset-w", (0.64, 0.14, 0.46), (-2.25, 2.04, 0.88), tilter_blue_mat, 0.02),
        cube(col_eq, "gantry-right-gusset-e", (0.64, 0.14, 0.46), (2.65, 2.04, 0.88), tilter_blue_mat, 0.02),
        # Engineering-Blue (#1C5D99) Hydraulic Power Pack Station (oil tank, chrome deck, pump motor & valve manifold)
        cube(col_eq, "gantry-blue-hyd-station", (1.78, 0.86, 1.16), (1.65, 2.32, 1.14), tilter_blue_mat, 0.04),
        cube(col_eq, "gantry-blue-hyd-top", (1.84, 0.92, 0.10), (1.65, 2.32, 1.76), silver_mat, 0.02),
        cyl(col_eq, "gantry-blue-hyd-motor", 0.22, 0.64, (1.32, 2.32, 2.06), tilter_blue_mat, 18),
        cube(col_eq, "gantry-blue-hyd-manifold", (0.52, 0.40, 0.44), (1.98, 2.32, 2.02), silver_mat, 0.02),
        # Rear motorized power-cable reel drum
        cyl(col_eq, "trolley-cable-reel", 0.42, 0.28, (2.78, -2.02, 1.15), tilter_yellow_mat, 20),
    ]
    tipper_frame[-1].rotation_euler.x = math.radians(90)

    # 6 Parallel Vertical Silver Hydraulic Hard-Pipes + Blue Clamps + Black High-Pressure Hoses on South Tower
    for p_idx, px_off in enumerate((-0.24, -0.10, 0.04, 0.18, 0.32, 0.46)):
        tipper_frame.append(cyl(col_eq, f"gantry-hyd-pipe-{p_idx}", 0.022, 2.95, (px_off, -2.01, 2.45), silver_mat, 10))
    for z_clamp in (1.45, 2.15, 2.85, 3.55):
        tipper_frame.append(cube(col_eq, f"gantry-pipe-clamp-{z_clamp}", (0.82, 0.07, 0.07), (0.11, -2.01, z_clamp), tilter_blue_mat))
    for h_idx, (p0, p1) in enumerate((
        ((-0.18, -2.02, 3.68), (-1.45, -1.58, 2.05)),
        ((0.12, -2.02, 3.58), (-1.25, -1.58, 1.92)),
        ((1.65, 2.08, 1.78), (0.15, 1.62, 2.45)),
    )):
        tipper_frame.append(beam(col_eq, f"gantry-black-hose-{h_idx}", p0, p1, 0.05, dark_mat))

    # CAD Signature Red X-Scissor / Fan Underframe Struts + Twin Heavy #1C5D99 Telescopic Hydraulic Lift Cylinders!
    for wy_tr in (-1.60, 1.60):
        tipper_frame.append(beam(col_eq, f"trolley-strut-fan-w-{wy_tr:+.1f}", (0.0, wy_tr, 0.62), (-2.55, wy_tr * 0.92, 1.52), 0.16, tilter_red_mat))
        tipper_frame.append(beam(col_eq, f"trolley-strut-fan-e-{wy_tr:+.1f}", (0.0, wy_tr, 0.62), (2.55, wy_tr * 0.92, 1.52), 0.16, tilter_red_mat))
        tipper_frame.append(beam(col_eq, f"trolley-strut-xw-{wy_tr:+.1f}", (-2.05, wy_tr, 0.62), (0.85, wy_tr * 0.92, 1.52), 0.13, tilter_red_mat))
        tipper_frame.append(beam(col_eq, f"trolley-strut-xe-{wy_tr:+.1f}", (2.05, wy_tr, 0.62), (-0.85, wy_tr * 0.92, 1.52), 0.13, tilter_red_mat))
    for side_y in (-1.54, 1.54):
        tipper_frame.append(cube(col_eq, f"hyd-clevis-low-{side_y:+.2f}", (0.38, 0.30, 0.32), (0.45, side_y, 0.72), tilter_blue_mat, 0.02))
        tipper_frame.append(beam(col_eq, f"hyd-main-barrel-{side_y:+.2f}", (0.45, side_y, 0.75), (-0.65, side_y, 1.68), 0.28, tilter_blue_mat))
        tipper_frame.append(beam(col_eq, f"hyd-main-stage2-{side_y:+.2f}", (-0.65, side_y, 1.68), (-1.15, side_y, 2.05), 0.18, silver_mat))

    # 3 Axles x 2 Wheels = 6 CAD White-Rimmed / Red-Hub Flanged Rail Wheels inside #1C5D99 Blue Bogie Axle Boxes!
    for wy in (-1.75, 1.75):
        for wx in (-2.10, 0.0, 2.10):
            bogie = cube(col_eq, f"trolley-bogie-box-{wx:+.2f}-{wy:+.2f}", (0.62, 0.40, 0.30), (wx, wy, 0.44), tilter_blue_mat, 0.02)
            rim = cyl(col_eq, f"trolley-w-rim-{wx:+.2f}-{wy:+.2f}", 0.30, 0.15, (wx, wy, 0.38), white_mark_mat, 24)
            rim.rotation_euler.x = math.radians(90)
            hub = cyl(col_eq, f"trolley-w-hub-{wx:+.2f}-{wy:+.2f}", 0.17, 0.18, (wx, wy, 0.38), tilter_red_mat, 18)
            hub.rotation_euler.x = math.radians(90)
            pin = cyl(col_eq, f"trolley-w-pin-{wx:+.2f}-{wy:+.2f}", 0.06, 0.24, (wx, wy, 0.38), silver_mat, 12)
            pin.rotation_euler.x = math.radians(90)
            tipper_frame.extend([bogie, rim, hub, pin])

    # -------------------------------------------------------------------------
    # 2. Heavy Box-Girder Tilting Cradle + 4 Pairs of Side Clamping Arms + West Yellow Safety Arch (`mobile-tipper-cradle-v4`)
    # -------------------------------------------------------------------------
    pivot_anchor = (-3.029, 0.0, 1.76)
    tipper_cradle = [
        cyl(col_eq, "cradle-hinge-pin-s", 0.16, 0.48, (-3.029, -1.46, 1.76), silver_mat, 20),
        cyl(col_eq, "cradle-hinge-pin-n", 0.16, 0.48, (-3.029, 1.46, 1.76), silver_mat, 20),
        # Lower & upper longitudinal clamping rails (#D9381E)
        cube(col_eq, "cradle-rail-low-s", (6.18, 0.24, 0.26), (0.0, -1.33, 1.74), tilter_red_mat, 0.02),
        cube(col_eq, "cradle-rail-low-n", (6.18, 0.24, 0.26), (0.0, 1.33, 1.74), tilter_red_mat, 0.02),
        cube(col_eq, "cradle-rail-up-s", (5.92, 0.20, 0.22), (0.05, -1.35, 4.24), tilter_red_mat, 0.02),
        cube(col_eq, "cradle-rail-up-n", (5.92, 0.20, 0.22), (0.05, 1.35, 4.24), tilter_red_mat, 0.02),
        # Under-bed cross bolsters & East (+X) heavy rear thrust shoe wall
        cube(col_eq, "cradle-bolster-w", (0.34, 2.82, 0.16), (-2.84, 0.0, 1.68), tilter_red_mat, 0.02),
        cube(col_eq, "cradle-bolster-e", (0.34, 2.82, 0.18), (2.84, 0.0, 1.68), tilter_red_mat, 0.02),
        cube(col_eq, "cradle-rear-shoe-e", (0.28, 2.86, 0.34), (3.12, 0.0, 1.84), tilter_red_mat, 0.02),
        cube(col_eq, "cradle-rear-wall-e", (0.18, 2.74, 1.12), (3.14, 0.0, 2.42), tilter_red_mat, 0.02),
        # Side-mounted high-frequency pneumatic vibrator module (blue housing + yellow motor drum)
        cube(col_eq, "cradle-vib-mount", (0.92, 0.26, 0.46), (0.35, -1.48, 2.48), tilter_blue_mat, 0.02),
        cyl(col_eq, "cradle-vib-motor", 0.18, 0.70, (0.35, -1.56, 2.48), tilter_yellow_mat, 18),
    ]
    tipper_cradle[0].rotation_euler.x = math.radians(90)
    tipper_cradle[1].rotation_euler.x = math.radians(90)
    tipper_cradle[-1].rotation_euler.y = math.radians(90)

    # 4 Pairs of Red-Orange Side Clamping Arms (`Side_Clamps_Arms`) with #1C5D99 Blue Clamping Pads!
    for arm_x in (-2.25, -0.65, 1.05, 2.65):
        for side_y in (-1.38, 1.38):
            tipper_cradle.append(cube(col_eq, f"cradle-clamp-arm-{arm_x:+.2f}-{side_y:+.2f}", (0.28, 0.22, 2.62), (arm_x, side_y, 3.02), tilter_red_mat, 0.02))
            tipper_cradle.append(cube(col_eq, f"cradle-clamp-pad-{arm_x:+.2f}-{side_y:+.2f}", (0.36, 0.10, 0.36), (arm_x, side_y * 0.945, 4.22), tilter_blue_mat, 0.02))
    # 4 Corner yellow twistlock guides + upper hydraulic trunnion clevises
    for cx_lk in (-2.92, 2.92):
        for cy_lk in (-1.28, 1.28):
            tipper_cradle.append(cube(col_eq, f"cradle-twist-{cx_lk:+.1f}-{cy_lk:+.1f}", (0.24, 0.14, 0.28), (cx_lk, cy_lk * 1.04, 1.88), tilter_yellow_mat, 0.01))
    for cy_rod in (-1.48, 1.48):
        tipper_cradle.append(cube(col_eq, f"cradle-hyd-clevis-{cy_rod:+.2f}", (0.40, 0.26, 0.36), (-1.15, cy_rod, 1.78), tilter_blue_mat, 0.02))
        tipper_cradle.append(beam(col_eq, f"cradle-hyd-rod-{cy_rod:+.2f}", (-1.15, cy_rod, 1.76), (-1.95, cy_rod, 1.08), 0.15, silver_mat))

    # West (-X) Discharge End Arched Yellow Tubular Protective Frame (`Yellow_Safety_Cage`, outside +-1.38m so 105-deg doors swing 100% clear!)
    cage_x0, cage_x1 = -3.04, -3.48
    for side_y in (-1.38, 1.38):
        tipper_cradle.append(beam(col_eq, f"cage-arch-low-{side_y:+.2f}", (cage_x0, side_y, 1.82), (cage_x1, side_y, 2.25), 0.085, tilter_yellow_mat))
        tipper_cradle.append(beam(col_eq, f"cage-arch-up-{side_y:+.2f}", (cage_x0, side_y, 4.38), (cage_x1, side_y, 4.52), 0.085, tilter_yellow_mat))
        tipper_cradle.append(beam(col_eq, f"cage-arch-front-{side_y:+.2f}", (cage_x1, side_y, 2.25), (cage_x1, side_y, 4.52), 0.085, tilter_yellow_mat))
    tipper_cradle.append(beam(col_eq, "cage-top-cross-1", (cage_x1, -1.38, 4.52), (cage_x1, 1.38, 4.52), 0.085, tilter_yellow_mat))
    tipper_cradle.append(beam(col_eq, "cage-top-bow-l", (cage_x1, -1.38, 4.52), (cage_x1 - 0.14, -0.55, 4.78), 0.085, tilter_yellow_mat))
    tipper_cradle.append(beam(col_eq, "cage-top-bow-m", (cage_x1 - 0.14, -0.55, 4.78), (cage_x1 - 0.14, 0.55, 4.78), 0.085, tilter_yellow_mat))
    tipper_cradle.append(beam(col_eq, "cage-top-bow-r", (cage_x1 - 0.14, 0.55, 4.78), (cage_x1, 1.38, 4.52), 0.085, tilter_yellow_mat))
    tipper_cradle.append(cyl(col_eq, "cage-status-led-red", 0.08, 0.16, (cage_x0 - 0.16, -1.46, 3.15), led_red_glow, 16))

    # -------------------------------------------------------------------------
    # 3. West-End Engineering-Blue Pin-Extractor & Dual-Door Opener Linkage (`mobile-tipper-claws-v5`, anchor (-3.029, 0.0, 1.76))
    # -------------------------------------------------------------------------
    tipper_claws = [
        # Lower & upper #1C5D99 blue actuator cross-beams (above Z=4.44m & below Z=1.72m so doors swing 0..105 deg unobstructed!)
        cube(col_eq, "claw-west-beam-low", (0.22, 2.68, 0.22), (-3.20, 0.0, 1.66), tilter_blue_mat, 0.02),
        cube(col_eq, "claw-west-beam-high", (0.22, 2.68, 0.22), (-3.20, 0.0, 4.46), tilter_blue_mat, 0.02),
    ]
    for cy_cl in (-1.34, 1.34):
        tipper_claws.append(cube(col_eq, f"claw-side-post-{cy_cl:+.2f}", (0.22, 0.18, 2.86), (-3.18, cy_cl, 3.06), tilter_blue_mat, 0.02))
        # Hydraulic vertical lock-bar pin extractor cylinders & yellow latch hooks (`自动拔销锁扣机构`)
        tipper_claws.append(cyl(col_eq, f"claw-pin-cyl-{cy_cl:+.2f}", 0.06, 0.52, (-3.22, cy_cl * 0.72, 1.64), silver_mat, 14))
        tipper_claws.append(cube(col_eq, f"claw-pin-hook-{cy_cl:+.2f}", (0.18, 0.16, 0.20), (-3.12, cy_cl * 0.72, 1.82), tilter_yellow_mat, 0.01))
        # Overhead hydraulic door-opening swing linkage arms + chrome cylinders (`自动推开门连杆机械臂`)
        tipper_claws.append(beam(col_eq, f"claw-swing-link-{cy_cl:+.2f}", (-3.24, cy_cl * 0.92, 4.46), (-3.08, cy_cl * 0.58, 4.26), 0.11, tilter_blue_mat))
        tipper_claws.append(beam(col_eq, f"claw-swing-cyl-{cy_cl:+.2f}", (-3.26, cy_cl * 1.02, 4.48), (-3.14, cy_cl * 0.74, 4.30), 0.075, silver_mat))

    # -------------------------------------------------------------------------
    # 4. CAD Cyan 20ft Bulk Container (`bulk-container-v4`, anchor (0,0,0), West -X discharge mouth!)
    # -------------------------------------------------------------------------
    c_len, c_wid, c_ht = 6.058, 2.438, 2.591
    hx, hy = c_len / 2.0, c_wid / 2.0  # 3.029, 1.219
    bulk_container = [
        cube(col_eq, "c20-wall-left", (c_len - 0.16, 0.09, c_ht - 0.24), (0.04, -hy + 0.045, c_ht / 2 + 0.04), container_cyan_mat, 0.01),
        cube(col_eq, "c20-wall-right", (c_len - 0.16, 0.09, c_ht - 0.24), (0.04, hy - 0.045, c_ht / 2 + 0.04), container_cyan_mat, 0.01),
        cube(col_eq, "c20-roof-panel", (c_len - 0.16, c_wid - 0.12, 0.09), (0.04, 0.0, c_ht - 0.045), container_cyan_mat, 0.01),
        # Closed rear wall at EAST (+X = +hx)!
        cube(col_eq, "c20-wall-east-rear", (0.10, c_wid - 0.12, c_ht - 0.24), (hx - 0.05, 0.0, c_ht / 2 + 0.04), container_cyan_mat, 0.01),
        # Dark interior cavity at WEST (-X = -hx) discharge opening!
        cube(col_eq, "c20-interior-cavity", (0.65, c_wid - 0.24, c_ht - 0.32), (-hx + 0.36, 0.0, c_ht / 2 + 0.04), container_inner_mat),
        # White CAD perimeter rails & corner posts
        cube(col_eq, "c20-top-rail-l", (c_len, 0.14, 0.14), (0.0, -hy + 0.07, c_ht - 0.07), white_mark_mat, 0.01),
        cube(col_eq, "c20-top-rail-r", (c_len, 0.14, 0.14), (0.0, hy - 0.07, c_ht - 0.07), white_mark_mat, 0.01),
        cube(col_eq, "c20-corner-post-wl", (0.16, 0.16, c_ht), (-hx + 0.08, -hy + 0.08, c_ht / 2), white_mark_mat, 0.01),
        cube(col_eq, "c20-corner-post-wr", (0.16, 0.16, c_ht), (-hx + 0.08, hy - 0.08, c_ht / 2), white_mark_mat, 0.01),
        cube(col_eq, "c20-corner-post-el", (0.16, 0.16, c_ht), (hx - 0.08, -hy + 0.08, c_ht / 2), white_mark_mat, 0.01),
        cube(col_eq, "c20-corner-post-er", (0.16, 0.16, c_ht), (hx - 0.08, hy - 0.08, c_ht / 2), white_mark_mat, 0.01),
        # Side markings & top loading hatches
        cube(col_eq, "c20-logo-left", (1.95, 0.02, 0.28), (0.15, -hy - 0.005, 1.85), white_mark_mat),
        cube(col_eq, "c20-logo-right", (1.95, 0.02, 0.28), (0.15, hy + 0.005, 1.85), white_mark_mat),
        cube(col_eq, "c20-warn-left", (0.32, 0.02, 0.32), (-1.85, -hy - 0.005, 1.85), tilter_yellow_mat),
        cube(col_eq, "c20-warn-right", (0.32, 0.02, 0.32), (-1.85, hy + 0.005, 1.85), tilter_yellow_mat),
        cyl(col_eq, "c20-top-hatch-w", 0.30, 0.09, (-1.55, 0.0, c_ht + 0.03), white_mark_mat, 18),
        cyl(col_eq, "c20-top-hatch-e", 0.30, 0.09, (1.55, 0.0, c_ht + 0.03), white_mark_mat, 18),
        # Bottom structure (-Z) with 14 transverse channel-steel ribs
        cube(col_eq, "c20-underfloor-recess", (c_len - 0.24, c_wid - 0.24, 0.06), (0.0, 0.0, 0.17), container_inner_mat),
        cube(col_eq, "c20-bottom-side-rail-l", (c_len, 0.15, 0.18), (0.0, -hy + 0.075, 0.09), white_mark_mat, 0.01),
        cube(col_eq, "c20-bottom-side-rail-r", (c_len, 0.15, 0.18), (0.0, hy - 0.075, 0.09), white_mark_mat, 0.01),
        cube(col_eq, "c20-bottom-center-spine", (c_len - 0.20, 0.18, 0.16), (0.0, 0.0, 0.08), container_rust_mat, 0.01),
    ]
    for rib_idx in range(14):
        rx_rib = -2.73 + rib_idx * (5.46 / 13.0)
        bulk_container.append(cube(col_eq, f"c20-bottom-rib-{rib_idx + 1:02d}", (0.11, c_wid - 0.18, 0.16), (rx_rib, 0.0, 0.08), container_rust_mat, 0.008))
    for corr_i in range(18):
        cx_corr = -2.65 + corr_i * (5.30 / 17.0)
        for sy_wall in (-hy + 0.02, hy - 0.02):
            bulk_container.append(cube(col_eq, f"c20-side-corr-{corr_i}-{sy_wall:.2f}", (0.12, 0.045, c_ht - 0.34), (cx_corr, sy_wall, c_ht / 2 + 0.04), container_cyan_mat))

    # -------------------------------------------------------------------------
    # 5. High-Detail West-End (-X = -3.029m) Articulated Double Doors (`door-l-v5` & `door-r-v5`)
    #    Complete with 8 hinge knuckles, 4 full-height chrome locking bars, 4 yellow cam-lock handles & warning decals!
    # -------------------------------------------------------------------------
    door_left = [
        cube(col_eq, "door-l-panel-outer", (0.058, 1.18, 2.34), (0.0, 0.61, 1.31), container_cyan_mat, 0.01),
        cube(col_eq, "door-l-panel-inner", (0.036, 1.14, 2.28), (0.026, 0.61, 1.31), container_inner_mat),
        cube(col_eq, "door-l-logo-mark", (0.016, 0.68, 0.18), (-0.034, 0.62, 1.88), white_mark_mat),
        cube(col_eq, "door-l-warn-decal", (0.016, 0.24, 0.24), (-0.034, 0.46, 1.44), tilter_yellow_mat),
    ]
    for dz_rib in (0.55, 1.05, 1.55, 2.05):
        door_left.append(cube(col_eq, f"door-l-stiff-{dz_rib}", (0.072, 1.14, 0.08), (-0.01, 0.61, dz_rib), white_mark_mat))
    for hz_knuckle in (0.32, 0.96, 1.64, 2.28):
        door_left.append(cyl(col_eq, f"door-l-hinge-{hz_knuckle}", 0.046, 0.16, (-0.02, 0.02, hz_knuckle), container_rust_mat, 14))
    for by_lock in (0.38, 0.88):
        door_left.append(cyl(col_eq, f"door-l-lockbar-{by_lock}", 0.025, 2.38, (-0.058, by_lock, 1.31), silver_mat, 14))
        door_left.append(cube(col_eq, f"door-l-handle-{by_lock}", (0.065, 0.24, 0.055), (-0.082, by_lock, 0.86), tilter_yellow_mat))

    door_right = [
        cube(col_eq, "door-r-panel-outer", (0.058, 1.18, 2.34), (0.0, -0.61, 1.31), container_cyan_mat, 0.01),
        cube(col_eq, "door-r-panel-inner", (0.036, 1.14, 2.28), (0.026, -0.61, 1.31), container_inner_mat),
        cube(col_eq, "door-r-cr-plaque", (0.016, 0.76, 0.20), (-0.034, -0.60, 1.88), white_mark_mat),
        cube(col_eq, "door-r-warn-decal", (0.016, 0.24, 0.24), (-0.034, -0.46, 1.44), tilter_yellow_mat),
    ]
    for dz_rib in (0.55, 1.05, 1.55, 2.05):
        door_right.append(cube(col_eq, f"door-r-stiff-{dz_rib}", (0.072, 1.14, 0.08), (-0.01, -0.61, dz_rib), white_mark_mat))
    for hz_knuckle in (0.32, 0.96, 1.64, 2.28):
        door_right.append(cyl(col_eq, f"door-r-hinge-{hz_knuckle}", 0.046, 0.16, (-0.02, -0.02, hz_knuckle), container_rust_mat, 14))
    for by_lock in (-0.38, -0.88):
        door_right.append(cyl(col_eq, f"door-r-lockbar-{by_lock}", 0.025, 2.38, (-0.058, by_lock, 1.31), silver_mat, 14))
        door_right.append(cube(col_eq, f"door-r-handle-{by_lock}", (0.065, 0.24, 0.055), (-0.082, by_lock, 0.86), tilter_yellow_mat))

    # -------------------------------------------------------------------------
    # 6. Under-Silo Telescopic Loader Head & 6-Axle Bulk Powder Tank Semi-Truck
    # -------------------------------------------------------------------------
    loader_head = [
        cyl(col_eq, "loader-upper-collar", 0.72, 0.42, (0, 0, 0.72), crane_yellow, 28),
        cone(col_eq, "loader-bellows-1", 0.68, 0.56, 0.55, (0, 0, 0.25), dark_mat, 28),
        cone(col_eq, "loader-bellows-2", 0.58, 0.46, 0.55, (0, 0, -0.22), container_cyan_mat, 28),
        cyl(col_eq, "loader-dust-skirt", 0.64, 0.28, (0, 0, -0.58), crane_orange, 28),
        cyl(col_eq, "loader-actuator-w", 0.08, 1.35, (-0.78, 0, 0.10), silver_mat, 14),
        cyl(col_eq, "loader-actuator-e", 0.08, 1.35, (0.78, 0, 0.10), silver_mat, 14),
    ]

    tank_truck = [
        cube(col_eq, "ttruck-cab-low", (2.72, 2.48, 1.38), (5.25, 0, 1.32), crane_orange, 0.08),
        cube(col_eq, "ttruck-cab-high", (2.40, 2.42, 1.48), (5.10, 0, 2.66), crane_orange, 0.10),
        cube(col_eq, "ttruck-roof-spoiler", (1.45, 2.34, 0.42), (4.80, 0, 3.55), white_mark_mat, 0.06),
        cube(col_eq, "ttruck-windshield", (0.14, 2.16, 0.98), (6.30, 0, 2.66), glass_mat),
        cube(col_eq, "ttruck-win-l", (1.28, 0.10, 0.88), (5.25, -1.22, 2.66), glass_mat),
        cube(col_eq, "ttruck-win-r", (1.28, 0.10, 0.88), (5.25, 1.22, 2.66), glass_mat),
        cube(col_eq, "ttruck-grille", (0.16, 1.66, 0.88), (6.62, 0, 1.38), dark_mat, 0.03),
        cube(col_eq, "ttruck-bumper", (0.36, 2.52, 0.42), (6.60, 0, 0.78), silver_mat, 0.04),
        cube(col_eq, "ttruck-headlight-l", (0.12, 0.36, 0.22), (6.66, -0.92, 0.96), white_mark_mat),
        cube(col_eq, "ttruck-headlight-r", (0.12, 0.36, 0.22), (6.66, 0.92, 0.96), white_mark_mat),
        cube(col_eq, "ttruck-mirror-l", (0.14, 0.18, 0.48), (6.15, -1.42, 2.68), dark_mat),
        cube(col_eq, "ttruck-mirror-r", (0.14, 0.18, 0.48), (6.15, 1.42, 2.68), dark_mat),
        cube(col_eq, "ttruck-chassis", (13.0, 2.42, 0.36), (-0.2, 0, 1.12), dark_mat, 0.04),
        cube(col_eq, "ttruck-fuel-tank", (1.85, 0.56, 0.56), (2.4, -1.16, 0.95), silver_mat, 0.04),
        cube(col_eq, "ttruck-compressor-box", (1.45, 0.65, 0.65), (2.4, 1.12, 1.02), tilter_blue_mat, 0.03),
        cube(col_eq, "ttruck-rear-bumper", (0.28, 2.44, 0.34), (-6.78, 0, 0.76), white_mark_mat, 0.03),
        cube(col_eq, "ttruck-taillight-l", (0.10, 0.38, 0.16), (-6.88, -0.92, 0.96), led_red_glow),
        cube(col_eq, "ttruck-taillight-r", (0.10, 0.38, 0.16), (-6.88, 0.92, 0.96), led_red_glow),
        cyl(col_eq, "ttruck-tank-main", 1.22, 8.8, (-1.65, 0, 2.48), silver_mat, 40),
        cone(col_eq, "ttruck-tank-front-cone", 1.22, 0.45, 0.95, (3.22, 0, 2.48), container_cyan_mat, 40),
        cone(col_eq, "ttruck-tank-rear-cone", 1.22, 0.45, 0.95, (-6.52, 0, 2.48), container_cyan_mat, 40),
        cube(col_eq, "ttruck-catwalk", (8.4, 0.65, 0.08), (-1.65, 0, 3.74), dark_mat),
        cube(col_eq, "ttruck-catwalk-rail", (8.4, 0.06, 0.06), (-1.65, 0.32, 4.18), crane_yellow),
        cube(col_eq, "ttruck-rear-ladder", (0.12, 0.48, 2.6), (-6.98, 0, 2.45), crane_yellow),
    ]
    tank_truck[18].rotation_euler.y = math.radians(90)
    tank_truck[19].rotation_euler.y = math.radians(90)
    tank_truck[20].rotation_euler.y = math.radians(-90)
    for dome_x in (-4.2, -1.65, 0.9):
        tank_truck.append(cyl(col_eq, f"ttruck-dome-{dome_x}", 0.38, 0.24, (dome_x, 0, 3.78), crane_orange, 20))
    for wx in (-5.2, -3.8, -2.4, 1.6, 3.0, 5.3):
        for wy in (-1.12, 1.12):
            tire = cyl(col_eq, f"ttruck-tire-{wx}-{wy}", 0.52, 0.35, (wx, wy, 0.52), dark_mat, 22)
            tire.rotation_euler.x = math.radians(90)
            rim = cyl(col_eq, f"ttruck-rim-{wx}-{wy}", 0.28, 0.37, (wx, wy, 0.52), silver_mat, 18)
            rim.rotation_euler.x = math.radians(90)
            tank_truck.extend([tire, rim])

    return (
        tipper_frame,
        tipper_cradle,
        pivot_anchor,
        tipper_claws,
        bulk_container,
        door_left,
        door_right,
        loader_head,
        tank_truck,
    )


def build_all():
    clear()
    scene = bpy.context.scene
    scene.unit_settings.system = "METRIC"
    scene.unit_settings.length_unit = "METERS"
    scene.render.engine = "BLENDER_EEVEE"

    # V6.2 CAD-Accurate Industrial PBR Materials
    apron_mat = mat("v62_bulk_apron", (0.20, 0.25, 0.32), metallic=0.06, roughness=0.78)
    ballast_mat = mat("v62_bulk_ballast", (0.28, 0.32, 0.38), metallic=0.04, roughness=0.88)
    cement_shell_mat = mat("v62_cement_silo", (0.85, 0.88, 0.92), metallic=0.34, roughness=0.34)
    flyash_shell_mat = mat("v62_flyash_silo", (0.74, 0.80, 0.87), metallic=0.44, roughness=0.32)
    leg_steel_mat = mat("v62_silo_steel", (0.30, 0.42, 0.55), metallic=0.52, roughness=0.36)
    dark_shed_mat = mat("v62_dark_shed_corrugated", (0.14, 0.17, 0.21), metallic=0.45, roughness=0.46)
    red_frame_mat = mat("v62_cad_red_steel", (0.86, 0.18, 0.12), metallic=0.36, roughness=0.34, emission=(0.24, 0.03, 0.02), strength=0.35)
    white_frame_mat = mat("v62_cad_white_steel", (0.94, 0.96, 0.98), metallic=0.14, roughness=0.30, emission=(0.20, 0.22, 0.24), strength=0.30)
    cyan_bag_mat = mat("v62_cad_cyan_baghouse", (0.04, 0.72, 0.86), metallic=0.30, roughness=0.32, emission=(0.02, 0.32, 0.44), strength=0.55)
    green_hood_mat = mat("v62_cad_green_hood", (0.12, 0.78, 0.28), metallic=0.28, roughness=0.34, emission=(0.04, 0.34, 0.10), strength=0.50)
    pit_magenta_mat = mat("v62_cad_pit_magenta", (0.82, 0.16, 0.78), metallic=0.22, roughness=0.32, emission=(0.45, 0.06, 0.42), strength=0.80)
    dark_mat = mat("v62_bulk_gunmetal", (0.15, 0.19, 0.25), metallic=0.62, roughness=0.38)
    silver_mat = mat("v62_bulk_silver", (0.76, 0.81, 0.86), metallic=0.82, roughness=0.22)
    crane_orange = mat("v62_bulk_orange", (0.94, 0.38, 0.06), metallic=0.30, roughness=0.34, emission=(0.35, 0.10, 0.01), strength=0.45)
    crane_yellow = mat("v62_bulk_yellow", (0.96, 0.72, 0.08), metallic=0.26, roughness=0.34, emission=(0.32, 0.22, 0.02), strength=0.40)
    cyan_glow = mat("v62_bulk_cyan_glow", (0.06, 0.78, 0.96), metallic=0.22, roughness=0.28, emission=(0.04, 0.48, 0.78), strength=1.2)
    emerald_glow = mat("v62_bulk_emerald_glow", (0.08, 0.82, 0.56), metallic=0.22, roughness=0.28, emission=(0.04, 0.52, 0.34), strength=1.2)
    glass_mat = mat("v62_bulk_glass", (0.35, 0.78, 0.98), metallic=0.12, roughness=0.14, alpha=0.42, emission=(0.12, 0.45, 0.72), strength=1.0)
    rail_mat = mat("v62_bulk_rail", (0.62, 0.68, 0.74), metallic=0.85, roughness=0.24)
    tie_mat = mat("v62_bulk_tie", (0.38, 0.40, 0.44), metallic=0.06, roughness=0.82)
    reserved_mat = mat("v62_reserved_ring", (0.28, 0.36, 0.46), metallic=0.15, roughness=0.70)

    # CAD 4-Color Silo Group Box Materials (supports both color names and hex codes from siteLayoutV4.json)
    _red_box = mat("v62_silo_box_red", (0.94, 0.22, 0.20), metallic=0.20, roughness=0.32, emission=(0.55, 0.08, 0.08), strength=1.1)
    _blue_box = mat("v62_silo_box_blue", (0.18, 0.52, 0.96), metallic=0.20, roughness=0.32, emission=(0.08, 0.28, 0.65), strength=1.1)
    _green_box = mat("v62_silo_box_green", (0.14, 0.82, 0.38), metallic=0.20, roughness=0.32, emission=(0.06, 0.45, 0.18), strength=1.1)
    _yellow_box = mat("v62_silo_box_yellow", (0.96, 0.76, 0.10), metallic=0.20, roughness=0.32, emission=(0.55, 0.40, 0.04), strength=1.1)
    box_mats = {
        "red": _red_box, "#EF4444": _red_box,
        "blue": _blue_box, "#3B82F6": _blue_box,
        "green": _green_box, "#22C55E": _green_box,
        "yellow": _yellow_box, "#EAB308": _yellow_box,
    }

    # Tipper, Container & DF4D Locomotive Materials
    tilter_blue_mat = mat("v62_tilter_blue", (0.11, 0.37, 0.62), metallic=0.40, roughness=0.32)
    container_cyan_mat = mat("v62_c20_cyan", (0.04, 0.68, 0.84), metallic=0.28, roughness=0.36, emission=(0.02, 0.24, 0.34), strength=0.35)
    container_rust_mat = mat("v62_c20_rust", (0.58, 0.38, 0.18), metallic=0.42, roughness=0.62)
    container_inner_mat = mat("v62_c20_inner", (0.14, 0.16, 0.18), metallic=0.52, roughness=0.55)
    led_red_glow = mat("v62_led_red", (1.0, 0.12, 0.08), emission=(1.0, 0.10, 0.05), strength=3.6)
    loco_teal = mat("v62_df4d_teal", (0.08, 0.34, 0.42), metallic=0.38, roughness=0.32)
    loco_cream = mat("v62_df4d_cream", (0.95, 0.92, 0.83), metallic=0.18, roughness=0.34)
    loco_red = mat("v62_df4d_red", (0.84, 0.16, 0.12), metallic=0.28, roughness=0.34)
    headlight_glow = mat("v62_df4d_headlight", (1.0, 0.96, 0.82), emission=(1.0, 0.94, 0.76), strength=5.5)
    hazard_mat = mat("v62_bulk_hazard", (0.95, 0.74, 0.08), metallic=0.18, roughness=0.40)

    # PBR Textures & Signboards
    attach_pbr_textures(apron_mat, albedo_file="concrete_albedo.png", rough_file="concrete_rough.png", uv_tile_m=14.0)
    attach_pbr_textures(ballast_mat, albedo_file="ballast_albedo.png", uv_tile_m=5.0)
    attach_pbr_textures(cement_shell_mat, albedo_file="silo_cement_albedo.png", normal_file="silo_steel_normal.png", normal_strength=0.42, uv_tile_m=10.0)
    attach_pbr_textures(flyash_shell_mat, albedo_file="silo_flyash_albedo.png", normal_file="silo_steel_normal.png", normal_strength=0.42, uv_tile_m=10.0)
    attach_pbr_textures(dark_shed_mat, rough_file="corrugated_rough.png", normal_file="corrugated_normal.png", normal_strength=0.48, uv_tile_m=5.0)
    attach_pbr_textures(hazard_mat, albedo_file="hazard_stripe_albedo.png", uv_tile_m=2.2)

    sign_mats = {
        "SILO-MOD-01": make_sign_material("v62_sign_silo_mod1", "sign_silo_cement.png", emission_strength=0.42),
        "SILO-MOD-02": make_sign_material("v62_sign_silo_mod2", "sign_silo_flyash.png", emission_strength=0.42),
        "SILO-MOD-03": make_sign_material("v62_sign_silo_mod3", "sign_silo_flyash_2.png", emission_strength=0.42),
        "SILO-MOD-04": make_sign_material("v62_sign_silo_mod4", "sign_silo_flyash_3.png", emission_strength=0.42),
    }
    sign_hopper_mat = make_sign_material("v62_sign_hopper_42m3", "sign_hopper_42m3.png", emission_strength=0.48)
    sign_exhaust_mat = make_sign_material("v62_sign_exhaust_down", "sign_exhaust_down.png", emission_strength=0.45)

    env_col = col("V62-BULK-ENV")
    # Bulk Yard Floor Slab WITH 4 Clean Pit Cutouts ([hopperCenterX - 2.8, hopperCenterX + 2.8] x [1521.0, 1532.4])
    # AND 4 Underground Conveyor Trench Skylight Cutouts ([elevatorCadX - 1.35, elevatorCadX + 1.35] x [1532.4, 1546.8])!
    pit_y0_cad, pit_y1_cad = 1521.0, 1532.4
    trench_y2_cad = 1546.8
    yard_x0_cad, yard_x1_cad = 3470.0, 4228.0
    yard_y0_cad, yard_y1_cad = 1503.6, 1608.0

    def add_slab_rect(tag, cx0_cad, cx1_cad, cy0_cad, cy1_cad):
        sx0, sy0 = local(cx0_cad, cy0_cad)
        sx1, sy1 = local(cx1_cad, cy1_cad)
        cube(env_col, f"bulk-floor-{tag}", (sx1 - sx0, sy1 - sy0, 0.24), ((sx0 + sx1) / 2.0, (sy0 + sy1) / 2.0, -0.16), apron_mat, 0.02)

    add_slab_rect("south", yard_x0_cad, yard_x1_cad, yard_y0_cad, pit_y0_cad)
    add_slab_rect("north", yard_x0_cad, yard_x1_cad, trench_y2_cad, yard_y1_cad)
    pit_intervals = sorted((rm.get("hopperCenterX", rm["cadX"] - 4.0) - 2.80, rm.get("hopperCenterX", rm["cadX"] - 4.0) + 2.80) for rm in BULK["unloadingComplexes"])
    cur_x = yard_x0_cad
    for p_i, (px0, px1) in enumerate(pit_intervals):
        if px0 > cur_x + 0.1:
            add_slab_rect(f"mid-pit-{p_i}", cur_x, px0, pit_y0_cad, pit_y1_cad)
        cur_x = px1
    if yard_x1_cad > cur_x + 0.1:
        add_slab_rect("mid-pit-end", cur_x, yard_x1_cad, pit_y0_cad, pit_y1_cad)

    trench_intervals = sorted((rm["elevatorCadX"] - 1.35, rm["elevatorCadX"] + 1.35) for rm in BULK["unloadingComplexes"])
    cur_tx = yard_x0_cad
    for t_i, (tx0, tx1) in enumerate(trench_intervals):
        if tx0 > cur_tx + 0.1:
            add_slab_rect(f"mid-trench-{t_i}", cur_tx, tx0, pit_y1_cad, trench_y2_cad)
        cur_tx = tx1
    if yard_x1_cad > cur_tx + 0.1:
        add_slab_rect("mid-trench-end", cur_tx, yard_x1_cad, pit_y1_cad, trench_y2_cad)

    # 30m Span Outdoor Gantry Crane Runway Rails
    rw = BULK["craneRunway"]
    rx0, _ = local(rw["minX"], rw["southRailY"])
    rx1, _ = local(rw["maxX"], rw["northRailY"])
    rcx = (rx0 + rx1) / 2
    rlen = rx1 - rx0
    for key, ry_cad in (("south", rw["southRailY"]), ("north", rw["northRailY"])):
        _, rly = local(rw["minX"], ry_cad)
        cube(env_col, f"bulk-gantry-plinth-{key}", (rlen, 1.35, 0.38), (rcx, rly, 0.19), dark_mat, 0.04)
        cube(env_col, f"bulk-gantry-rail-{key}", (rlen, 0.22, 0.24), (rcx, rly, 0.48), crane_yellow, 0.02)

    for t in BULK["tracks"]:
        add_rail_track(env_col, t["id"], t["cadY"], BULK["trackRangeX"][0], BULK["trackRangeX"][1], rail_mat, tie_mat, ballast_mat, buffer_mat=hazard_mat)

    add_40_silos_and_4_boxes(
        env_col,
        cement_shell_mat,
        flyash_shell_mat,
        leg_steel_mat,
        dark_mat,
        cyan_glow,
        emerald_glow,
        crane_yellow,
        silver_mat,
        box_mats,
        sign_mats,
    )
    add_reserved_silo_rings(env_col, reserved_mat, crane_orange)
    add_unloading_rooms_and_elevators(
        env_col,
        dark_shed_mat,
        red_frame_mat,
        white_frame_mat,
        cyan_bag_mat,
        green_hood_mat,
        pit_magenta_mat,
        leg_steel_mat,
        dark_mat,
        crane_yellow,
        silver_mat,
        crane_orange,
        sign_hopper_mat,
        sign_exhaust_mat,
    )
    add_cad_sloped_air_slides(env_col, leg_steel_mat, cyan_bag_mat, white_frame_mat, crane_yellow)

    eq_col = col("V62-BULK-EQUIP")
    (
        t_frame,
        t_cradle,
        cradle_anchor,
        t_claws,
        b_container,
        b_door_l,
        b_door_r,
        l_head,
        t_truck,
    ) = build_tipper_and_containers(
        eq_col,
        red_frame_mat,
        tilter_blue_mat,
        crane_yellow,
        container_cyan_mat,
        container_rust_mat,
        container_inner_mat,
        white_frame_mat,
        led_red_glow,
        crane_orange,
        crane_yellow,
        dark_mat,
        silver_mat,
        glass_mat,
    )

    df4d_col = col("V62-DF4D-LOCO")
    df4d_objs = build_df4d_locomotive_actor(
        df4d_col, loco_teal, loco_cream, loco_red, crane_yellow, dark_mat, glass_mat, silver_mat, headlight_glow
    )

    wagon_empty_col = col("V62-BULK-WAGON-EMPTY")
    wagon_empty_objs = make_container_flatcar_chassis(
        wagon_empty_col, "bwag-empty", leg_steel_mat, dark_mat, silver_mat, crane_yellow
    )

    wagon_dual_col = col("V62-BULK-WAGON-DUAL20")
    wagon_dual_objs = make_container_flatcar_chassis(
        wagon_dual_col, "bwag-dual", leg_steel_mat, dark_mat, silver_mat, crane_yellow
    )
    wagon_dual_objs.extend(
        make_closed_20ft_bulk_container(
            wagon_dual_col, "bwag-c20-west", (-3.26, 0.0, 1.31), container_cyan_mat, white_frame_mat, crane_yellow, dark_mat
        )
    )
    wagon_dual_objs.extend(
        make_closed_20ft_bulk_container(
            wagon_dual_col, "bwag-c20-east", (3.26, 0.0, 1.31), container_cyan_mat, white_frame_mat, crane_yellow, dark_mat
        )
    )

    assets = {
        "ash-core-v4": (list(env_col.objects), (0.0, 0.0, 0.0)),
        "mobile-tipper-frame-v4": (t_frame, (0.0, 0.0, 0.0)),
        "mobile-tipper-cradle-v4": (t_cradle, cradle_anchor),
        "mobile-tipper-claws-v5": (t_claws, cradle_anchor),
        "bulk-container-v4": (b_container, (0.0, 0.0, 0.0)),
        "bulk-container-door-l-v5": (b_door_l, (0.0, 0.0, 0.0)),
        "bulk-container-door-r-v5": (b_door_r, (0.0, 0.0, 0.0)),
        "silo-loader-head-v4": (l_head, (0.0, 0.0, 0.0)),
        "tank-truck-v4": (t_truck, (0.0, 0.0, 0.0)),
        "df7g-locomotive-v6": (df4d_objs, (0.0, 0.0, 0.0)),
        "bulk-wagon-empty-v6": (wagon_empty_objs, (0.0, 0.0, 0.0)),
        "bulk-wagon-dual20-v6": (wagon_dual_objs, (0.0, 0.0, 0.0)),
    }
    for key, (objs, anchor) in assets.items():
        export_group(objs, f"{key}-medium.glb", anchor)

    # Remove deprecated bellows chute GLB if present
    stale_bellows = EXPORT_DIR / "tipper-bellows-chute-v5-medium.glb"
    if stale_bellows.exists():
        stale_bellows.unlink()

    bpy.ops.wm.save_as_mainfile(filepath=str(BLEND_PATH))
    print("BULK_V62_CAD_DRACO_ASSETS_EXPORTED")


if __name__ == "__main__":
    build_all()
