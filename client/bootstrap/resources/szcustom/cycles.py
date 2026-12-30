"""Blender background entry point. Inputs are an exported glTF and a frozen game frame."""
import json
import math
from pathlib import Path
import sys

import bpy
import numpy as np
from mathutils import Matrix, Vector

PI = math.pi
BLOOM_GAIN = 4.0


def node(tree, kind, x, y, label=""):
    item = tree.nodes.new(kind)
    item.location = x, y
    item.label = label
    return item


def connect(tree, socket, value):
    if isinstance(value, bpy.types.NodeSocket):
        tree.links.new(value, socket)
    else:
        socket.default_value = value


def math_node(tree, op, a, b, x, y):
    kind = 'ShaderNodeMath'
    if tree.type == 'COMPOSITING' and hasattr(bpy.types, 'CompositorNodeMath'):
        kind = 'CompositorNodeMath'
    m = node(tree, kind, x, y)
    m.operation = op
    connect(tree, m.inputs[0], a)
    connect(tree, m.inputs[1], b)
    return m.outputs[0]


def panorama(file, sky=False):
    # GL face order and orientation. Blender stores image rows bottom-up.
    cube = np.fromfile(file, np.uint8)
    n = math.isqrt(cube.size // 18)
    cube = cube.reshape(6, n, n, 3)
    w, h = n * 4, n * 2
    data = np.ones((h, w, 4), dtype=np.float32)
    longitude = (.5 - (np.arange(w, dtype=np.float32) + .5) / w) * (2 * PI)
    for row in range(0, h, 64):
        lat = ((np.arange(row, min(h, row+64), dtype=np.float32)[:, None]+.5)/h-.5)*PI
        x, z = np.cos(lat)*np.cos(longitude), -np.cos(lat)*np.sin(longitude)
        y = np.broadcast_to(np.sin(lat), x.shape)
        major = np.maximum(np.maximum(abs(x), abs(y)), abs(z))
        rgb = data[row:row+64, :, :3]
        for face, (axis, s, t) in enumerate(((x,-z,-y), (-x,z,-y), (y,x,z),
                                                (-y,x,-z), (z,x,-y), (-z,-x,-y))):
            mask = axis == major
            if not mask.any():
                continue
            scale = (.5*n)/major[mask]
            u, v = s[mask]*scale + (.5*n-.5), t[mask]*scale + (.5*n-.5)
            u, v = u.clip(0, n-1), v.clip(0, n-1)
            i, j = u.astype(int), v.astype(int)
            du, dv = (u-i)[:, None], (v-j)[:, None]
            i1, j1 = (i+1).clip(max=n-1), (j+1).clip(max=n-1)
            a = cube[face,j,i]*(1-du) + cube[face,j,i1]*du
            b = cube[face,j1,i]*(1-du) + cube[face,j1,i1]*du
            rgb[mask] = (a*(1-dv) + b*dv) / 255
        if sky:
            # The sky pass already has its display curve. Undo the compositor curve for camera rays.
            target = np.power(rgb, 2.2)/1.379 + .02/.30
            a, b, c = .15*(1-target), .05-.5*target, .004-.06*target
            rgb[:] = np.maximum(0, (-b+np.sqrt(np.maximum(0,b*b-4*a*c)))/(6*a))
        else:
            rgb[:] = rgb*rgb*(.75+.25*rgb)
    im = bpy.data.images.new("World / "+file.stem, w, h, float_buffer=True, alpha=False)
    im.colorspace_settings.name = 'Non-Color'
    im.pixels.foreach_set(data.ravel())
    im.update()
    im.pack()
    return im


def environment(scene, frame, root):
    world = bpy.data.worlds.new("World / "+frame["weather"])
    scene.world = world
    world.use_nodes = True
    t = world.node_tree
    t.nodes.clear()
    ray = node(t, "ShaderNodeLightPath", -440, 380)
    sky = panorama(root/'sky.rgb', frame.get('skySource') != 'reflection')

    def background(key, scale, y):
        tex = node(t, "ShaderNodeTexEnvironment", -740, y, key)
        tex.image = sky if key == 'sky' or not (root/(key+'.rgb')).exists() else panorama(root/(key+'.rgb'))
        bg = node(t, "ShaderNodeBackground", -420, y, key)
        connect(t, bg.inputs[0], tex.outputs[0])
        bg.inputs[1].default_value = scale
        return bg.outputs[0]

    diffuse = background('diffuse', 0, -330)
    reflection = background('reflection', frame["exposure"]*max(frame['lightmap'][0:3]), -640)
    visible = background('sky', 1, 0)
    mix = node(t, "ShaderNodeMixShader", -160, -220, "Reflections")
    connect(t, mix.inputs[0], ray.outputs["Is Glossy Ray"])
    connect(t, mix.inputs[1], diffuse)
    connect(t, mix.inputs[2], reflection)
    camera = node(t, "ShaderNodeMixShader", 40, 100, "Visible sky")
    visible_sky = ray.outputs["Is Camera Ray"]
    if frame.get('water', {}).get('profiles') and frame['water']['quality'] > 1:
        # The sharp water reflection sees the visible sky. Rough materials retain the IBL probe.
        mirror = math_node(t, 'MULTIPLY', ray.outputs['Is Singular Ray'], ray.outputs['Is Reflection Ray'], -230, 550)
        visible_sky = math_node(t, 'MAXIMUM', visible_sky, mirror, -20, 550)
    connect(t, camera.inputs[0], visible_sky)
    connect(t, camera.inputs[1], mix.outputs[0])
    connect(t, camera.inputs[2], visible)
    connect(t, node(t, "ShaderNodeOutputWorld", 270, 100).inputs[0], camera.outputs[0])


def xyz(v):
    return Vector((v[0], -v[2], v[1]))


def game_camera(scene, frame, collection):
    def matrix(values):
        return Matrix([values[i:i+4] for i in range(0, 16, 4)]).transposed()
    x, z = frame['origin']
    camera = bpy.data.cameras.new("Game camera")
    obj = bpy.data.objects.new(camera.name, camera)
    collection.objects.link(obj)
    scene.camera = obj
    obj.matrix_world = (Matrix.Rotation(PI/2, 4, 'X') @ Matrix.Translation((-x, 0, -z))
                        @ matrix(frame['view']).inverted())
    proj = matrix(frame['projection'])
    w, h = frame['size']
    camera.sensor_fit = 'HORIZONTAL'
    camera.lens = camera.sensor_width * abs(proj[0][0]) / 2
    camera.shift_x, camera.shift_y = proj[0][2]/2, proj[1][2]*h/(2*w)
    camera.clip_start, camera.clip_end = .025, 8000
    scene.render.resolution_x, scene.render.resolution_y = w, h
    scene.render.resolution_percentage = 100
    for screen in bpy.data.screens:
        for area in screen.areas:
            if area.type == 'VIEW_3D':
                area.spaces.active.region_3d.view_perspective = 'CAMERA'
                area.spaces.active.clip_end = 8000


def attenuation(light, params):
    # Cancel Cycles' inverse square falloff. The game uses distance normalized by range.
    light.use_nodes = True
    t = light.node_tree
    t.nodes.clear()
    path = node(t, 'ShaderNodeLightPath', -1150, 220)
    dist = math_node(t, 'DIVIDE', path.outputs['Ray Length'], params['range'], -920, 180)
    quad = math_node(t, 'MULTIPLY', dist, params['quadratic'], -720, 180)
    linear = math_node(t, 'ADD', quad, params['linear'], -520, 180)
    product = math_node(t, 'MULTIPLY', linear, dist, -320, 180)
    denom = math_node(t, 'ADD', product, 1, -120, 180)
    edge = math_node(t, 'SUBTRACT', 1, dist, -720, -140)
    fade = math_node(t, 'MULTIPLY', edge, 5, -520, -140)
    fade.node.use_clamp = True
    ratio = math_node(t, 'DIVIDE', fade, denom, 80, 20)
    ratio.node.use_clamp = True
    falloff = node(t, 'ShaderNodeLightFalloff', 280, 20)
    connect(t, falloff.inputs[0], ratio)
    emission = node(t, 'ShaderNodeEmission', 480, 20)
    connect(t, emission.inputs['Strength'], falloff.outputs['Constant'])
    connect(t, node(t, 'ShaderNodeOutputLight', 680, 20).inputs[0], emission.outputs[0])


def lighting(frame, collection):
    def add(name, kind, color, power, pos, direction):
        lamp = bpy.data.lights.new(name, kind)
        obj = bpy.data.objects.new(name, lamp)
        collection.objects.link(obj)
        obj.location = xyz(pos)
        if direction.length > 1e-6:
            obj.rotation_euler = direction.to_track_quat('-Z', 'Y').to_euler()
        peak = max(max(color), 1e-8)
        lamp.color = [max(0,c/peak) for c in color]
        lamp.energy = peak * power * frame['exposure']
        return lamp
    sun = add('Sun / Moon', 'SUN', frame['sun'][:3], PI*max(0, 1-.1/max(.1,frame['direction'][1])), (0, 50, 0), -xyz(frame['direction']))
    sun.angle = math.radians(.53)
    for p in frame['lights']:
        spot = p['type'].lower() == 'spot'
        for key in ('color', 'ambient'):
            if max(p[key]) <= 0:
                continue
            lamp = add(p['type']+' / '+key, 'SPOT' if spot else 'POINT', p[key],
                       4*PI*PI*p['scale'], p['position'], xyz(p['direction']))
            lamp.use_shadow = p['shadows'] and key == 'color'
            lamp.shadow_soft_size = .035
            if spot:
                lamp.spot_size = math.radians(2*p['outer'])
                lamp.spot_blend = max(0, 1-p['inner']/max(p['outer'], .001))
            if key == 'ambient':
                lamp.specular_factor = 0
            attenuation(lamp, p)


def light_table(frame):
    # The world lightmap is linear RGB. glTF UVs start at the top, Blender pixels at the bottom.
    table = np.array(frame["lightmap"], dtype=np.float32).reshape(16, 16, 3)
    rgba = np.ones((16, 16, 4), dtype=np.float32)
    rgba[:, :, :3] = table[::-1]
    image = bpy.data.images.new("World / lightmap", 16, 16, float_buffer=True, alpha=False)
    image.colorspace_settings.name = 'Non-Color'
    image.pixels.foreach_set(rgba.ravel())
    image.update()
    image.pack()
    return image


def glow_output(t, color, frame, x, y, cutout):
    # The client adds emission *after* tone mapping. An AOV keeps the glow separate from GI.
    scale = node(t, 'ShaderNodeVectorMath', x, y, 'Exposed emission')
    scale.operation = 'SCALE'
    connect(t, scale.inputs[0], color)
    scale.inputs['Scale'].default_value = frame['exposure']
    signal = scale.outputs[0]
    if cutout:
        # Keep thin cutouts in the range of the native bloom buffer, without
        # the extra gain used for solid lamps. Limit before averaging samples.
        limit = node(t, 'ShaderNodeVectorMath', x+210, y, 'Cutout glow')
        limit.operation = 'MINIMUM'
        connect(t, limit.inputs[0], signal)
        limit.inputs[1].default_value = (1, 1, 1)
        compensate = node(t, 'ShaderNodeVectorMath', x+420, y, 'Native brightness')
        compensate.operation = 'SCALE'
        connect(t, compensate.inputs[0], limit.outputs[0])
        compensate.inputs['Scale'].default_value = 1 / BLOOM_GAIN
        signal = compensate.outputs[0]
    # mcsa130 writes display-encoded glow per fragment before pixel resolve.
    encode = node(t, 'ShaderNodeGamma', x+630, y, 'Bloom encoding')
    connect(t, encode.inputs[0], signal)
    encode.inputs[1].default_value = 1 / 2.2
    glow = node(t, 'ShaderNodeOutputAOV', x+840, y, 'Game glow')
    glow.aov_name = 'Game glow'
    connect(t, glow.inputs['Color'], encode.outputs[0])


def ambient(t, bsdf, frame, lightmap, terrain, cutout, leaf, grass=False):
    # Game diffuse IBL is baked visibility times irradiance sampled along the shading normal.
    # It must not be added a second time on indirect bounces or light other objects like a lamp.
    env = bpy.data.images.get('World / diffuse')
    if not env:
        return
    x, y = bsdf.location
    def multiply(left, right, dx, dy, label):
        n = node(t, 'ShaderNodeMixRGB', x+dx, y+dy, label)
        n.blend_type = 'MULTIPLY'
        n.inputs[0].default_value = 1
        connect(t, n.inputs[1], left)
        connect(t, n.inputs[2], (right, right, right, 1) if isinstance(right, (float, int)) else right)
        return n.outputs[0]
    normal = bsdf.inputs["Normal"]
    irradiance = node(t, 'ShaderNodeTexEnvironment', x-1350, y+900, 'Diffuse IBL')
    irradiance.image = env
    geom = node(t, 'ShaderNodeNewGeometry', x-1580, y+900)
    direction = normal.links[0].from_socket if normal.is_linked else geom.outputs['Normal']
    if leaf:
        # The game samples diffuse IBL with the same normal on either side
        # of a leaf card. Cycles orients the back face towards the ray.
        sign = math_node(t, 'MULTIPLY', geom.outputs['Backfacing'], -2, x-1820, y+1230)
        sign = math_node(t, 'ADD', sign, 1, x-1620, y+1230)
        orient = node(t, 'ShaderNodeVectorMath', x-1410, y+1230, 'Leaf orientation')
        orient.operation = 'SCALE'
        connect(t, orient.inputs[0], direction)
        connect(t, orient.inputs['Scale'], sign)
        direction = orient.outputs[0]
    connect(t, irradiance.inputs[0], direction)
    tex = node(t, 'ShaderNodeTexImage', x-1350, y+545, 'Block and sky lighting')
    tex.image = lightmap
    tex.extension = 'EXTEND'
    if terrain:
        uv = node(t, 'ShaderNodeUVMap', x-1580, y+525)
        uv.uv_map = 'UVMap.001'
        connect(t, tex.inputs[0], uv.outputs[0])
    else:
        # glTF node extras become Blender object properties, including on shared meshes.
        uv = node(t, 'ShaderNodeAttribute', x-1580, y+525, 'Instance light')
        uv.attribute_type = 'INSTANCER' if grass else 'OBJECT'
        uv.attribute_name = '_LIGHT' if grass else 'gameLightUV'
        connect(t, tex.inputs[0], uv.outputs['Vector'])
    diffuse = multiply(irradiance.outputs[0], tex.outputs[0], -1000, 900, 'Ambient')
    base = bsdf.inputs["Base Color"]
    shaded = multiply(diffuse, base.links[0].from_socket if base.is_linked else base.default_value[:],
                      -790, 900, 'Ambient albedo')
    path = node(t, 'ShaderNodeLightPath', x-800, y+590)
    visible = path.outputs['Is Camera Ray']
    if frame.get('water', {}).get('profiles') and frame['water']['quality'] > 0:
        # The bed and reflected banks also receive the game's baked irradiance.
        visible = math_node(t, 'SUBTRACT', 1, path.outputs['Is Diffuse Ray'], x-590, y+330)
    shading = multiply(shaded, visible, -565, 900, 'Direct view')
    strength = bsdf.inputs["Emission Strength"]
    emission = bsdf.inputs["Emission Color"]
    if strength.is_linked or strength.default_value > 0:
        value = strength.links[0].from_socket if strength.is_linked else strength.default_value
        color = emission.links[0].from_socket if emission.is_linked else emission.default_value[:]
        previous = multiply(color, value, -565, 620, 'Emissive material')
        # AOV output bypasses the surface shader and therefore its coverage.
        alpha = bsdf.inputs['Alpha']
        if alpha.is_linked or alpha.default_value < 1:
            coverage = alpha.links[0].from_socket if alpha.is_linked else alpha.default_value
            previous = multiply(previous, coverage, -355, 410, 'Glow coverage')
        glow_output(t, previous, frame, x-330, y+640, cutout)
    for link in list(strength.links):
        t.links.remove(link)
    connect(t, emission, shading)
    strength.default_value = frame['exposure']


def texture_source(socket):
    pending = [socket]
    while pending:
        socket = pending.pop()
        if not socket.is_linked:
            continue
        source = socket.links[0].from_node
        if source.type == 'TEX_IMAGE' and source.image:
            return source
        pending.extend(source.inputs)
    return None


def thin_cutout(bsdf, coverage):
    # A mostly solid light fixture may use the same alpha test as strands
    # of tiny bulbs. Preserve the solid-lamp response when holes are sparse.
    emission = bsdf.inputs["Emission Strength"]
    if not emission.is_linked and emission.default_value <= 0:
        return True
    source = texture_source(bsdf.inputs["Alpha"])
    if not source:
        return False
    image = source.image
    if image not in coverage:
        pixels = np.empty(len(image.pixels), dtype=np.float32)
        image.pixels.foreach_get(pixels)
        coverage[image] = np.mean(pixels[3::4] >= .4) if pixels.size else 1
    return coverage[image] < .9


def biome_tint(t, bsdf, material):
    key = material.get("gameBiomeAttribute")
    if not key:
        return
    base = bsdf.inputs["Base Color"]
    # Locate the imported texture before adding occlusion or lighting nodes.
    source = texture_source(bsdf.inputs["Normal"] if material.get("gameBiomeNormalMask") else base)
    if not source:
        return
    source.image.alpha_mode = 'CHANNEL_PACKED'
    x, y = bsdf.location
    tint = node(t, 'ShaderNodeAttribute', x-950, y+330, 'Tree colour')
    tint.attribute_type = 'OBJECT'
    tint.attribute_name = key
    mix = node(t, 'ShaderNodeMixRGB', x-455, y+495, 'Biome mask')
    mix.blend_type = 'MULTIPLY'
    connect(t, mix.inputs[0], source.outputs['Alpha'])
    connect(t, mix.inputs[1], base.links[0].from_socket if base.is_linked else base.default_value[:])
    # diffuse_multiply_biome_color multiplies the linear albedo by the
    # uniform directly. The palette is not a second sRGB texture.
    connect(t, mix.inputs[2], tint.outputs['Vector'])
    connect(t, base, mix.outputs[0])


def leaf_density():
    # Keep one full-resolution mesh. Only the alpha sampler needs a footprint.
    for mesh in bpy.data.meshes:
        if not mesh.uv_layers or not any(m and 'gameLeafTexture' in m for m in mesh.materials):
            continue
        if not mesh.polygons or len(mesh.loops) != len(mesh.polygons)*3:
            continue
        vertices = np.empty((len(mesh.vertices), 3), np.float32)
        indices = np.empty(len(mesh.loops), np.int32)
        uv = np.empty((len(mesh.loops), 2), np.float32)
        mesh.vertices.foreach_get('co', vertices.ravel())
        mesh.loops.foreach_get('vertex_index', indices)
        mesh.uv_layers[0].data.foreach_get('uv', uv.ravel())
        a, b, c = vertices[indices].reshape(-1, 3, 3).transpose(1, 0, 2)
        area = np.linalg.norm(np.cross(b-a, c-a), axis=1)
        a, b, c = uv.reshape(-1, 3, 2).transpose(1, 0, 2)
        u, v = b-a, c-a
        uv_area = np.abs(u[:, 0]*v[:, 1] - u[:, 1]*v[:, 0])
        density = np.sqrt(np.divide(uv_area, area, out=np.zeros_like(area), where=area > 1e-10))
        attr = mesh.attributes.new('Game leaf density', 'FLOAT', 'FACE')
        attr.data.foreach_set('value', density)


def leaf_mask(t, bsdf, levels, frame, root, images):
    source = texture_source(bsdf.inputs['Alpha'])
    if not source or not levels:
        return
    original = source.outputs['Alpha']
    targets = [link.to_socket for link in original.links]
    source.image.alpha_mode = 'CHANNEL_PACKED'
    x, y = bsdf.location
    x -= 550 + len(levels)*275
    y -= 1400
    cam = node(t, 'ShaderNodeCameraData', x, y, 'Distance to current camera')
    density = node(t, 'ShaderNodeAttribute', x, y-220, 'UV / metre')
    density.attribute_name = 'Game leaf density'
    focal = abs(frame['projection'][0])*frame['size'][0]*.5
    footprint = math_node(t, 'MULTIPLY', cam.outputs['View Distance'], density.outputs['Fac'], x+210, y)
    scale = node(t, 'ShaderNodeVectorMath', x, y-450, 'Instance scale')
    scale.operation = 'LENGTH'
    unit = node(t, 'ShaderNodeVectorTransform', x-230, y-450, 'Local unit')
    unit.vector_type = 'VECTOR'
    unit.convert_from = 'OBJECT'
    unit.convert_to = 'WORLD'
    unit.inputs['Vector'].default_value = (1, 0, 0)
    connect(t, scale.inputs[0], unit.outputs[0])
    footprint = math_node(t, 'DIVIDE', footprint, scale.outputs['Value'], x+210, y-270)
    mask = original
    for i, (name, width, height) in enumerate(levels):
        if name not in images:
            alpha = np.fromfile(root/(name+'.rgb'), np.uint8).reshape(height, width)
            pixels = np.ones((height, width, 4), np.float32)
            pixels[:, :, :3] = alpha[::-1, :, None] / np.float32(255)
            image = bpy.data.images.new(name, width=width, height=height, alpha=False)
            image.colorspace_settings.name = 'Non-Color'
            image.pixels.foreach_set(pixels.ravel())
            image.update()
            image.pack()
            images[name] = image
        col = x + 445 + 275*i
        tex = node(t, 'ShaderNodeTexImage', col, y-450, 'Native foliage coverage')
        tex.image = images[name]
        tex.interpolation = 'Closest'
        if source.inputs[0].is_linked:
            connect(t, tex.inputs[0], source.inputs[0].links[0].from_socket)
        select = math_node(t, 'GREATER_THAN', footprint, focal / math.sqrt(2*width*height), col, y)
        mix = node(t, 'ShaderNodeMixRGB', col, y-190, 'Leaf alpha')
        connect(t, mix.inputs[0], select)
        connect(t, mix.inputs[1], mask)
        connect(t, mix.inputs[2], tex.outputs[0])
        mask = mix.outputs[0]
    for socket in targets:
        connect(t, socket, mask)


def water_depth():
    """Bake vertical distance to the exported bed, independent of the export camera."""
    from functools import lru_cache
    from mathutils.bvhtree import BVHTree
    beds = []
    wet = []
    bpy.context.view_layer.update()
    for obj in bpy.context.scene.objects:
        if obj.type != 'MESH':
            continue
        if obj.data.name.startswith("Terrain "):
            # Terrain tiles are already in Blender world coordinates after glTF import.
            bounds = [obj.matrix_world @ Vector(v) for v in obj.bound_box]
            beds.append((obj, tuple(min(v[i] for v in bounds) for i in range(2)),
                         tuple(max(v[i] for v in bounds) for i in range(2))))
        indices = {slot.slot_index for slot in obj.material_slots if slot.material and 'gameWater' in slot.material}
        if indices:
            # World-space depths can differ for instances of a single mesh.
            # Finish reassignments before evaluating any of the bed meshes.
            if obj.data.users > 1:
                obj.data = obj.data.copy()
            wet.append((obj, indices))
    if not wet:
        return
    depsgraph = bpy.context.evaluated_depsgraph_get()
    down = Vector((0, 0, -1))
    # Limit acceleration structures to the current tile and its neighbours.
    @lru_cache(maxsize=4)
    def bed_tree(bed):
        return BVHTree.FromObject(bed, depsgraph)

    for obj, indices in wet:
        mesh = obj.data
        depths = np.zeros(len(mesh.vertices), dtype=np.float32)
        cache = {}
        corners = [obj.matrix_world @ Vector(v) for v in obj.bound_box]
        nearby = [(bed, lo, hi) for bed, lo, hi in beds
                  if all(min(p[k] for p in corners) <= hi[k] and max(p[k] for p in corners) >= lo[k]
                         for k in range(2))]
        slots = np.empty(len(mesh.polygons), dtype=np.int32)
        mesh.polygons.foreach_get("material_index", slots)
        for face in np.flatnonzero(np.isin(slots, list(indices))):
            for i in mesh.polygons[int(face)].vertices:
                p = obj.matrix_world @ mesh.vertices[i].co
                key = tuple(p)
                if key not in cache:
                    best = 64.
                    for bed, lo, hi in nearby:
                        if not (lo[0] <= p.x <= hi[0] and lo[1] <= p.y <= hi[1]):
                            continue
                        hit = bed_tree(bed).ray_cast(p + down*.005, down, best)
                        if hit[0] is not None:
                            best = min(best, hit[3] + .005)
                    cache[key] = best
                depths[i] = cache[key]
        attr = mesh.attributes.new('Water depth', 'FLOAT', 'POINT')
        attr.data.foreach_set("value", depths)
    bed_tree.cache_clear()


def water_shader(material, frame, root, images, lightmap):
    water = frame['water']
    params = water['profiles'][material['gameWater']]
    terrain = material['gameWater'] == 'terrain'
    t = material.node_tree
    t.nodes.clear()

    def vector(op, a, b, x, y, label=""):
        v = node(t, 'ShaderNodeVectorMath', x, y, label)
        v.operation = op
        connect(t, v.inputs[0], a)
        if b is not None:
            connect(t, v.inputs['Scale'] if op == 'SCALE' else v.inputs[1], b)
        return v.outputs['Value' if op == 'DOT_PRODUCT' else 'Vector']

    def mix(f, a, b, x, y, label):
        n = node(t, 'ShaderNodeMixRGB', x, y, label)
        for i, value in enumerate((f, a, b)):
            connect(t, n.inputs[i], value)
        return n.outputs[0]

    def blend(f, a, b, x, y, label):
        n = node(t, 'ShaderNodeMixShader', x, y, label)
        for i, value in enumerate((f, a, b)):
            connect(t, n.inputs[i], value)
        return n.outputs[0]

    geom = node(t, 'ShaderNodeNewGeometry', -3200, 0)
    # glTF import maps game (x,y,z) to Blender (x,-z,y). Keep wave phase
    # continuous across chunk borders even if the camera is moved after export.
    x0, z0 = (a+b for a, b in zip(frame['origin'], water['offset']))
    pos = vector('MULTIPLY', geom.outputs['Position'], (.1, -.1, 0), -2980, 100)
    uv = vector('ADD', pos, (x0/10, z0/10, 0), -2760, 100, 'World XZ / 10')
    time = node(t, 'ShaderNodeValue', -2770, 330, 'Wave time (s)')
    time.outputs[0].default_value = water['time']

    def sample(index, scale, speed, dx, dy, y):
        name = params['maps'][index]
        if name not in images:
            w, h = water['textures'][name]
            rgb = np.fromfile(root/(name+'.rgb'), np.uint8).reshape(h, w, 3)
            pixels = np.ones((h, w, 4), dtype=np.float32)
            # Both GL readback and Blender pixels start at the bottom row.
            pixels[:, :, :3] = rgb / np.float32(255)
            image = bpy.data.images.new(name, width=w, height=h, alpha=False)
            image.colorspace_settings.name = 'Non-Color'
            image.pixels.foreach_set(pixels.ravel())
            image.update()
            image.pack()
            images[name] = image
        coord = vector('SCALE', uv, scale, -2520, y)
        shift = vector('SCALE', (dx*speed, dy*speed, 0), time.outputs[0], -2520, y-210)
        tex = node(t, 'ShaderNodeTexImage', -2050, y, ('Small waves', 'Large waves', 'Wave noise')[index])
        tex.image = images[name]
        connect(t, tex.inputs[0], vector('ADD', coord, shift, -2300, y))
        return tex.outputs[0]

    def waves(index, dx, dy, y):
        scale, speed = params['shifts'][2*index:2*index+2]
        a = sample(index, scale, speed, dx, dy, y)
        b = sample(index, 1.1*scale, 1.1*speed, -dx, -dy, y-460)
        total = vector('ADD', a, b, -1710, y)
        signed = vector('SUBTRACT', total, (1, 1, 1), -1500, y)
        weight = 2*params['weights'][index]
        return vector('MULTIPLY', signed, (-weight, weight, 0), -1280, y, 'Wave slopes')

    small = waves(0, .1, -.05, 1050)
    large = waves(1, -.05, .1, 100)
    noise = sample(2, 1, .1, -.1, .05, -855)
    green = node(t, 'ShaderNodeSeparateXYZ', -1700, -855)
    connect(t, green.inputs[0], noise)
    factor = math_node(t, 'SQRT', green.outputs[1], 0, -1490, -855)
    slopes = mix(factor, large, small, -1050, 300, 'Wave amplitudes')
    r2 = vector('DOT_PRODUCT', slopes, slopes, -820, 470)
    height = math_node(t, 'SQRT', math_node(t, 'SUBTRACT', 1, r2, -610, 470), 0, -410, 470)
    base = geom.outputs['Normal']
    tangent = vector('SUBTRACT', slopes, vector('PROJECT', slopes, base, -820, 30), -600, 30)
    up = vector('SCALE', base, height, -200, 470)
    normal = vector('NORMALIZE', vector('ADD', up, tangent, 10, 360), None, 220, 360, 'Water normal')
    incoming = geom.outputs['Incoming']
    facing = vector('DOT_PRODUCT', incoming, normal, 450, -10)
    grazing = math_node(t, 'SUBTRACT', 1, facing, 670, -10)
    cube = math_node(t, 'POWER', grazing, 3, 880, -10)
    f = math_node(t, 'ADD', .2, math_node(t, 'MULTIPLY', .8, cube, 1090, -10), 1300, -10)
    f.node.use_clamp = True
    f.node.label = 'Water reflectivity'
    color = (*params['color'], 1)
    # Apply reflectivity exactly once. With ray tracing enabled the reflected
    # lobe comes from the scene. The cheaper modes sample the environment.
    albedo = params["color"]
    if water['quality'] < 2:
        env = bpy.data.images.get('World / reflection') or bpy.data.images['World / sky']
        reflection = node(t, 'ShaderNodeTexEnvironment', 880, 630, 'Captured reflection')
        reflection.image = env
        outgoing = vector('SCALE', incoming, -1, 450, 640)
        connect(t, reflection.inputs[0], vector('REFLECT', outgoing, normal, 660, 640))
        sky = mix(params['sky'], color, reflection.outputs[0], 1250, 630, 'Skybox contribution')
        tint = vector('MULTIPLY', sky, params['reflection'], 1490, 630, 'Reflection tint')
        albedo = mix(f, color, tint, 1710, 630, 'Water and reflected sky')
    bsdf = node(t, 'ShaderNodeBsdfPrincipled', 3340, 450, 'Water lighting')
    bsdf.inputs['Specular IOR Level'].default_value = 0
    bsdf.inputs['Roughness'].default_value = 1
    connect(t, bsdf.inputs['Normal'], normal)
    connect(t, bsdf.inputs['Base Color'], color if water['quality'] > 1 else albedo)
    ambient(t, bsdf, frame, lightmap, terrain, False, False)
    # The client retains 87% of the sun term in shadow, including at the bank.
    # Only the remaining 13% is shadowed by Cycles.
    cosine = vector('DOT_PRODUCT', normal, xyz(frame['direction']), 1770, 1860)
    sun = math_node(t, 'MAXIMUM', math_node(t, 'SUBTRACT', cosine, .1, 2000, 1860), 0, 2210, 1860)
    direct = vector('SCALE', tuple(.87*v for v in frame['sun'][:3]), sun, 2420, 1860)
    fill = vector('MULTIPLY', albedo, direct, 2650, 1860)
    emission = bsdf.inputs['Emission Color']
    if emission.is_linked:
        fill = vector('ADD', fill, emission.links[0].from_socket, 3060, 1860, 'Water sunlight')
    connect(t, emission, fill)
    bsdf.inputs['Emission Strength'].default_value = frame['exposure']
    connect(t, bsdf.inputs['Base Color'], vector('SCALE', albedo, .13, 3020, 240))
    surface = bsdf.outputs[0]
    if water['quality'] > 1:
        # Use scene rays instead of screen-space tracing so off-screen objects can reflect too.
        glossy = node(t, 'ShaderNodeBsdfAnisotropic', 3350, 1000, 'Scene reflections')
        glossy.inputs['Color'].default_value = (*params['reflection'], 1)
        glossy.inputs['Roughness'].default_value = 0
        connect(t, glossy.inputs['Normal'], normal)
        surface = blend(f, surface, glossy.outputs[0], 3670, 840, 'Reflected scene')

    if water['quality'] > 0:
        depth = node(t, 'ShaderNodeAttribute', 1480, -600, 'Depth below surface')
        depth.attribute_name = 'Water depth'
        d = depth.outputs['Fac']
        cosine = vector('DOT_PRODUCT', base, incoming, 1480, -920)
        distance = math_node(t, 'DIVIDE', d, math_node(t, 'MAXIMUM', cosine, .01, 1690, -920), 1900, -920)

        def transmit(length, density, bias, y):
            exponent = math_node(t, 'MULTIPLY', length, -density, 2120, y)
            value = math_node(t, 'POWER', math.e, exponent, 2330, y)
            result = math_node(t, 'SUBTRACT', value, bias, 2540, y)
            result.node.use_clamp = True
            return result

        transmission = transmit(distance, *params['weights'][2:], -920)
        brightness = transmit(d, *params['darkening'], -610)
        through = node(t, 'ShaderNodeBsdfRefraction', 3350, -710, 'Refracted bed')
        through.inputs['IOR'].default_value = 1.333
        through.inputs['Roughness'].default_value = 0
        connect(t, through.inputs['Color'], brightness)
        connect(t, through.inputs['Normal'], normal)
        surface = blend(transmission, surface, through.outputs[0], 3940, 460, 'Depth fade')
    else:
        cam = node(t, 'ShaderNodeCameraData', 2330, -720)
        fade = node(t, 'ShaderNodeMapRange', 2570, -720, 'Low quality distance fade')
        fade.interpolation_type = 'SMOOTHSTEP'
        connect(t, fade.inputs[0], cam.outputs['View Distance'])
        for socket, value in zip(list(fade.inputs)[1:5], (10, 20, .7, 1) if terrain else (4, 14, .4, .8)):
            socket.default_value = value
        through = node(t, 'ShaderNodeBsdfTransparent', 3350, -710)
        surface = blend(fade.outputs[0], through.outputs[0], surface, 3940, 460, 'Distance fade')
    if terrain:
        # The underside of the native water sheet uses the body colour, without reflections.
        horizontal = vector('MULTIPLY', incoming, (1, 1, 0), 2880, -1170)
        length = node(t, 'ShaderNodeVectorMath', 3100, -1170)
        length.operation = 'LENGTH'
        connect(t, length.inputs[0], horizontal)
        distance = math_node(t, 'MULTIPLY', length.outputs['Value'],
                             node(t, 'ShaderNodeLightPath', 3090, -1390).outputs['Ray Length'], 3340, -1170)
        fade = node(t, 'ShaderNodeMapRange', 3560, -1170, 'Underwater visibility')
        fade.interpolation_type = 'SMOOTHSTEP'
        connect(t, fade.inputs[0], distance)
        for socket, value in zip(list(fade.inputs)[1:5], (.5, 2, .2, 1.2)):
            socket.default_value = value
        underside = blend(fade.outputs[0], node(t, 'ShaderNodeBsdfTransparent', 3580, -900).outputs[0],
                           bsdf.outputs[0], 3930, -760, 'Underwater')
        surface = blend(geom.outputs['Backfacing'], surface, underside, 4180, -40, 'Water side')
    # Light reaching the bed is attenuated by the transmission branch above.
    # Do not let the surface cast an opaque shadow over the bed a second time.
    path = node(t, 'ShaderNodeLightPath', 3930, 1100)
    clear = node(t, 'ShaderNodeBsdfTransparent', 3940, 700)
    surface = blend(path.outputs['Is Shadow Ray'], surface, clear.outputs[0], 4190, 460, 'Light through water')
    connect(t, node(t, 'ShaderNodeOutputMaterial', 4420, 460).inputs[0], surface)


def grass_instances(scene):
    patches = [o for o in scene.objects if "gameGrassCount" in o]
    if not patches:
        return
    source = next(o for o in scene.objects if o.get("gameGrassTemplate"))
    source.hide_render = True
    source.hide_set(True)
    g = bpy.data.node_groups.new("Game / Grass LOD 0", "GeometryNodeTree")
    for direction in ('INPUT', 'OUTPUT'):
        g.interface.new_socket(name="Geometry", in_out=direction, socket_type='NodeSocketGeometry')
    def attr(name, x, y, dtype='FLOAT_VECTOR'):
        a = node(g, 'GeometryNodeInputNamedAttribute', x, y, name)
        a.data_type = dtype
        a.inputs['Name'].default_value = name
        return a.outputs['Attribute']
    template = node(g, 'GeometryNodeObjectInfo', -280, 400, 'Native grass mesh')
    template.inputs['Object'].default_value = source
    inst = node(g, 'GeometryNodeInstanceOnPoints', 10, 450)
    connect(g, inst.inputs['Points'], node(g, 'NodeGroupInput', -280, 550).outputs[0])
    connect(g, inst.inputs['Instance'], template.outputs['Geometry'])

    # Positions are converted by the importer. Custom attributes stay in
    # game coordinates. Convert the quaternion basis and swap Y/Z scales.
    split = node(g, 'ShaderNodeSeparateXYZ', -970, -300)
    connect(g, split.inputs[0], attr('_ROTATION', -1190, -300))
    rot = node(g, 'FunctionNodeQuaternionToRotation', -540, -280)
    connect(g, rot.inputs['W'], attr('_W', -970, -90, 'FLOAT'))
    connect(g, rot.inputs['X'], split.outputs['X'])
    connect(g, rot.inputs['Y'], math_node(g, 'MULTIPLY', split.outputs['Z'], -1, -770, -510))
    connect(g, rot.inputs['Z'], split.outputs['Y'])
    scale = node(g, 'ShaderNodeCombineXYZ', -530, 0)
    axes = node(g, 'ShaderNodeSeparateXYZ', -750, 120)
    connect(g, axes.inputs[0], attr('_SCALE', -970, 130))
    for k, axis in enumerate('XZY'):
        connect(g, scale.inputs[k], axes.outputs[axis])
    if hasattr(bpy.types, 'GeometryNodeSetInstanceTransform'):
        # The shader scales AFTER the slope rotations, i.e. T S R.
        ts = node(g, 'FunctionNodeCombineTransform', -285, 50)
        connect(g, ts.inputs['Translation'], node(g, 'GeometryNodeInputPosition', -530, 120).outputs[0])
        connect(g, ts.inputs['Scale'], scale.outputs[0])
        r = node(g, 'FunctionNodeCombineTransform', -285, -285)
        connect(g, r.inputs['Rotation'], rot.outputs[0])
        matrix = node(g, 'FunctionNodeMatrixMultiply', 10, 0)
        connect(g, matrix.inputs[0], ts.outputs[0])
        connect(g, matrix.inputs[1], r.outputs[0])
        result = node(g, 'GeometryNodeSetInstanceTransform', 260, 440)
        connect(g, result.inputs['Instances'], inst.outputs[0])
        connect(g, result.inputs['Transform'], matrix.outputs[0])
    else:
        connect(g, inst.inputs['Rotation'], rot.outputs[0])
        connect(g, inst.inputs['Scale'], scale.outputs[0])
        result = inst
    connect(g, node(g, 'NodeGroupOutput', 500, 450).inputs[0], result.outputs[0])
    for obj in patches:
        if len(obj.data.vertices) != obj["gameGrassCount"] or not all(
                a in obj.data.attributes for a in ('_ROTATION', '_W', '_SCALE', '_GROUND', '_TINT', '_BIOME', '_LIGHT')):
            raise RuntimeError(f"Incomplete grass data for {obj.name}")
        obj.modifiers.new("Grass LOD 0", 'NODES').node_group = g
    scene["Grass instances"] = sum(o["gameGrassCount"] for o in patches)


def grass_shader(material, frame, lightmap):
    t = material.node_tree
    image = next(n.image for n in t.nodes if n.type == 'TEX_IMAGE')
    t.nodes.clear()
    tex = node(t, 'ShaderNodeTexImage', -1480, -150, 'Grass atlas')
    tex.image = image
    image.colorspace_settings.name = 'Non-Color'
    image.alpha_mode = 'CHANNEL_PACKED'

    def field(name, x, y):
        a = node(t, 'ShaderNodeAttribute', x, y, name)
        a.attribute_type = 'INSTANCER'
        a.attribute_name = name
        return a.outputs['Vector']

    def vector(op, a, b, x, y):
        n = node(t, 'ShaderNodeVectorMath', x, y)
        n.operation = op
        connect(t, n.inputs[0], a)
        connect(t, n.inputs[1], b)
        return n.outputs[0]

    # Biome tint is applied in display space before the game's gamma decode.
    color = vector('ADD', tex.outputs['Color'], field('_TINT', -1460, -490), -1120, -100)
    color = vector('MULTIPLY', color, field('_BIOME', -1140, -350), -890, -100)
    color = vector('MAXIMUM', color, (0, 0, 0), -675, -100)
    gamma = node(t, 'ShaderNodeGamma', -460, -100)
    gamma.inputs[1].default_value = 2.2
    connect(t, gamma.inputs[0], color)
    normal = node(t, 'ShaderNodeVectorRotate', -700, -530, 'Block normal')
    normal.rotation_type = 'X_AXIS'
    normal.inputs['Angle'].default_value = PI/2
    connect(t, normal.inputs['Vector'], field('_GROUND', -930, -530))
    bsdf = node(t, 'ShaderNodeBsdfPrincipled', 0, 0)
    bsdf.inputs['Specular IOR Level'].default_value = 0
    bsdf.inputs['Roughness'].default_value = 1
    connect(t, bsdf.inputs['Base Color'], gamma.outputs[0])
    connect(t, bsdf.inputs['Normal'], normal.outputs[0])
    connect(t, bsdf.inputs['Alpha'], math_node(t, 'GREATER_THAN', tex.outputs['Alpha'], .4, -450, -315))
    connect(t, node(t, 'ShaderNodeOutputMaterial', 360, 0).inputs['Surface'], bsdf.outputs[0])
    ambient(t, bsdf, frame, lightmap, False, True, False, grass=True)


def snow_group(state, image, terrain):
    # Share the game pass across the whole scene. Only the albedo changes.
    # Coverage, cutout alpha, tangent normals and emission stay independent.
    t = bpy.data.node_groups.new('Snow / ' + ('Blocks' if terrain else 'Models'), 'ShaderNodeTree')
    t.interface.new_socket(name='Base Color', in_out='INPUT', socket_type='NodeSocketColor')
    t.interface.new_socket(name='Color', in_out='OUTPUT', socket_type='NodeSocketColor')
    source = node(t, 'NodeGroupInput', 0, 0).outputs['Base Color']
    geom = node(t, 'ShaderNodeNewGeometry', 0, 0)
    coord = node(t, 'ShaderNodeTexCoord', 0, 0)

    def m(op, a, b=0, clamp=False):
        result = math_node(t, op, a, b, 0, 0)
        result.node.use_clamp = clamp
        return result

    def v(op, a, b=None):
        n = node(t, 'ShaderNodeVectorMath', 0, 0)
        n.operation = op
        connect(t, n.inputs[0], a)
        if b is not None:
            connect(t, n.inputs['Scale'] if op == 'SCALE' else n.inputs[1], b)
        return n.outputs['Value' if op in ('LENGTH', 'DOT_PRODUCT') else 'Vector']

    def split(vec):
        n = node(t, 'ShaderNodeSeparateXYZ', 0, 0)
        connect(t, n.inputs[0], vec)
        return n.outputs

    def pair(a, b):
        n = node(t, 'ShaderNodeCombineXYZ', 0, 0)
        connect(t, n.inputs[0], a)
        connect(t, n.inputs[1], b)
        return n.outputs[0]

    def mix(f, a, b, mode='MIX'):
        n = node(t, 'ShaderNodeMixRGB', 0, 0)
        n.blend_type = mode
        for i, value in enumerate((f, a, b)):
            connect(t, n.inputs[i], value)
        return n.outputs[0]

    def smooth(a, lo, hi):
        n = node(t, 'ShaderNodeMapRange', 0, 0)
        n.interpolation_type = 'SMOOTHSTEP'
        connect(t, n.inputs['Value'], a)
        n.inputs['From Min'].default_value = lo
        n.inputs['From Max'].default_value = hi
        return n.outputs[0]

    def gamma(color, power):
        n = node(t, 'ShaderNodeGamma', 0, 0)
        connect(t, n.inputs[0], color)
        n.inputs[1].default_value = power
        return n.outputs[0]

    # Exclusion boxes fade back to the full cover over one world unit.
    zone = 1
    for box in state['exclusions']:
        center = (box['x'], -box['z'], box['y'])
        size = (box['dx'], box['dz'], box['dy'])
        delta = v('ABSOLUTE', v('SUBTRACT', geom.outputs['Position'], center))
        dx, dy, dz = split(v('SUBTRACT', delta, size))
        zone = m('MINIMUM', zone, m('MAXIMUM', m('MAXIMUM', dx, dy), dz), True)
    if state['exclusions']:
        zone = m('MULTIPLY', zone, m('GREATER_THAN', zone, .001))

    if terrain:
        flags = node(t, 'ShaderNodeAttribute', 0, 0, 'Block snow and plant flags')
        flags.attribute_name = '_SNOW'
        exposure, factor, leaves = split(flags.outputs['Vector'])
        grass = flags.outputs['Alpha']
        mask = m('MULTIPLY', exposure, factor)
        level = node(t, 'ShaderNodeUVMap', 0, 0, 'Skylight')
        level.uv_map = 'UVMap.001'
        sky = m('SUBTRACT', 1, split(level.outputs[0])[1])
        sky = m('ADD', .8, m('MULTIPLY', factor, m('SUBTRACT', sky, .8)))
        # X/Z on upward faces, X/Y or Y/Z on walls. The chunk origin is
        # aligned to a multiple of the eight-block texture period.
        x, z, y = split(v('MULTIPLY', geom.outputs['Position'], (1, -1, 1)))
        nx, _, ny = split(v('ABSOLUTE', geom.outputs['Normal']))
        wall = m('LESS_THAN', ny, .5)
        side = m('LESS_THAN', nx, .5)
        u = m('ADD', x, m('MULTIPLY', m('MULTIPLY', wall, m('SUBTRACT', 1, side)), m('SUBTRACT', y, x)))
        w = m('ADD', z, m('MULTIPLY', m('MULTIPLY', wall, side), m('SUBTRACT', y, z)))
        s, r, _ = split(coord.outputs['UV'])
        plant_uv = v('SCALE', v('MODULO', pair(s, m('SUBTRACT', 1, r)), (.046875, .046875, 1)), 2)
        uv = mix(m('MAXIMUM', leaves, grass), pair(u, w), plant_uv)
        color = gamma(source, 1 / 2.2)
    else:
        level = node(t, 'ShaderNodeAttribute', 0, 0, 'Instance skylight')
        level.attribute_type = 'OBJECT'
        level.attribute_name = 'gameLightUV'
        # Invert texel-centre addressing to recover the model's sky level / 15.
        sky = m('DIVIDE', m('SUBTRACT', 15.5, m('MULTIPLY', 16, split(level.outputs['Vector'])[1])), 15)
        # Cycles flips the shading normal on the reverse side of a card.
        sign = m('SUBTRACT', 1, m('MULTIPLY', geom.outputs['Backfacing'], 2))
        up = m('MULTIPLY', split(geom.outputs['Normal'])[2], sign)
        mask = m('MULTIPLY', smooth(sky, .8, .95), smooth(up, 0, .4))
        x, z, y = split(coord.outputs['Object'])
        bias = m('MULTIPLY', y, .25)
        uv = pair(m('ADD', x, bias), m('SUBTRACT', bias, z))
        color = source

    # Height is derived from diffuse intensity, before normal mapping and lighting.
    ramp = m('MULTIPLY', m('SUBTRACT', mask, .25), 1.35, True)
    ramp = m('MULTIPLY', ramp, m('SUBTRACT', 1, m('LESS_THAN', mask, .5)))
    height = m('MULTIPLY', v('LENGTH', color), 1.35)
    amount = m('POWER', m('SUBTRACT', m('MULTIPLY', ramp, 2), height, True), 3)
    exposed = m('MULTIPLY', zone, smooth(sky, .8, .95))
    cool = m('MULTIPLY', exposed, m('LESS_THAN', amount, .2))
    base = mix(cool, color, (.989, 1.078, 1.15, 1), 'MULTIPLY')
    tex = node(t, 'ShaderNodeTexImage', 0, 0, 'Captured snow cover')
    tex.image = image
    connect(t, tex.inputs[0], v('SCALE', uv, .125))
    cover = v('MULTIPLY', tex.outputs[0], state['tint'])
    weight = m('MULTIPLY', amount, zone)
    if terrain:
        lum = v('DOT_PRODUCT', color, (.2126, .7152, .0722))
        blue = v('SCALE', (.8, .948, 1), m('MULTIPLY', lum, 4, True))
        overlay = mix(1, blue, mix(weight, blue, cover), 'OVERLAY')
        cover = mix(leaves, cover, v('SCALE', overlay, .75))
        cover = mix(m('MULTIPLY', grass, .5), cover, blue, 'MULTIPLY')
        leaf_weight = m('MULTIPLY', amount, exposed)
        weight = m('ADD', weight, m('MULTIPLY', leaves, m('SUBTRACT', leaf_weight, weight)))
        result = gamma(mix(weight, base, cover), 2.2)
    else:
        result = mix(weight, base, gamma(cover, 2.2))
    output = node(t, 'NodeGroupOutput', 0, 0)
    connect(t, output.inputs['Color'], result)
    # Position shared nodes by dependency depth to keep all controls editable.
    columns = {}
    for n in t.nodes:
        x = max((link.from_node.location.x + 320
                 for s in n.inputs for link in s.links), default=0)
        n.location = x, columns.get(x, 0)
        columns[x] = n.location.y - (550 if n.type in ('TEX_IMAGE', 'NEW_GEOMETRY') else 350)
    return t


def snow_materials(frame, root):
    if 'snow' not in frame:
        return {}
    state = frame['snow']
    w, h = state['width'], state['height']
    rgb = np.fromfile(root/'snow.rgb', np.uint8).reshape(h, w, 3)
    pixels = np.ones((h, w, 4), dtype=np.float32)
    pixels[:, :, :3] = rgb / np.float32(255)
    image = bpy.data.images.new('World / snow', width=w, height=h, alpha=False)
    image.colorspace_settings.name = 'Non-Color'
    image.pixels.foreach_set(pixels.ravel())
    image.update()
    image.pack()
    return {terrain: snow_group(state, image, terrain) for terrain in (False, True)}


def snow_tint_shader(t, bsdf, tint):
    # The snow_mask hook replaces the ordinary slope mask. It reads interpolated
    # vertex red (tree wind uses alpha here) and tints the authored diffuse.
    x, y = bsdf.location
    base = bsdf.inputs["Base Color"]
    mask = node(t, 'ShaderNodeAttribute', x-1670, y+1650, 'Branch mask')
    mask.attribute_name = '_SNOW_TINT'
    level = node(t, 'ShaderNodeAttribute', x-1670, y+1260, 'Instance skylight')
    level.attribute_name = 'gameLightUV'
    level.attribute_type = 'OBJECT'
    uv = node(t, 'ShaderNodeSeparateXYZ', x-1440, y+1260)
    connect(t, uv.inputs[0], level.outputs['Vector'])
    light = node(t, 'ShaderNodeMapRange', x-1250, y+1260, 'Sky exposure')
    light.interpolation_type = 'SMOOTHSTEP'
    connect(t, light.inputs['Value'], math_node(t, 'SUBTRACT', 1, uv.outputs['Y'], x-1440, y+1020))
    light.inputs['From Min'].default_value = (15*.8+.5)/16
    light.inputs['From Max'].default_value = (15*.95+.5)/16
    srgb = math_node(t, 'POWER', mask.outputs['Fac'], 1/2.2, x-1440, y+1650)
    weight = math_node(t, 'DIVIDE', srgb, 1.1, x-1250, y+1650)
    weight = math_node(t, 'MULTIPLY', weight, light.outputs[0], x-1060, y+1650)
    color = base.links[0].from_socket if base.is_linked else base.default_value[:]
    for i, (f, rgb) in enumerate(((weight, tint), (light.outputs[0], (.989, 1.078, 1.15)))):
        n = node(t, 'ShaderNodeMixRGB', x-835+i*215, y+1500, 'Branch tint' if not i else 'Ambient snow tint')
        n.blend_type = 'MULTIPLY'
        connect(t, n.inputs[0], f)
        connect(t, n.inputs[1], color)
        connect(t, n.inputs[2], (*rgb, 1))
        color = n.outputs[0]
    connect(t, base, color)


def snow_shader(t, bsdf, group):
    base = bsdf.inputs['Base Color']
    n = node(t, 'ShaderNodeGroup', bsdf.location.x-560, bsdf.location.y+800, group.name)
    n.node_tree = group
    connect(t, n.inputs['Base Color'], base.links[0].from_socket if base.is_linked else base.default_value[:])
    connect(t, base, n.outputs['Color'])


def soil_images(frame, root):
    images = []
    for layer in frame['groundMix']:
        w, h = layer['width'], layer['height']
        pixels = np.fromfile(root / (layer['key']+'.rgb'), np.uint8).reshape((h, w, 4))
        image = bpy.data.images.new("Ground / "+layer['name'].rsplit('/', 1)[-1], w, h, alpha=False)
        image.colorspace_settings.name = 'Non-Color'
        # GL row zero and Blender row zero are both at V=0. Only the ordinary
        # PNG/glTF path (top left) requires the usual UV flip on import.
        pixels[:, :, 3] = 255
        image.pixels.foreach_set((pixels.astype(np.float32)/255).ravel())
        image.pack()
        images.append(image)
    return images


def soil_group(frame, images, profile):
    """Match the ground shader after interpolation, including its 13-way palette."""
    tree = bpy.data.node_groups.new('Terrain / Ground mix '+str(profile), 'ShaderNodeTree')
    tree.interface.new_socket(name="Original road", in_out='INPUT', socket_type='NodeSocketFloat')
    tree.interface.new_socket(name="Albedo", in_out='OUTPUT', socket_type='NodeSocketColor')
    group_input = node(tree, 'NodeGroupInput', -1350, -1840)
    output = node(tree, 'NodeGroupOutput', 4450, 0)
    # Place arithmetic in rows by operation depth so individual materials
    # and their weight curves remain editable after opening the .blend.
    rows = {}

    def add(kind, column, label=''):
        row = rows.setdefault(column, 0)
        rows[column] = row + 1
        return node(tree, kind, column*205, -row*235, label)

    def m(op, a, b, column):
        row = rows.setdefault(column, 0)
        rows[column] += 1
        return math_node(tree, op, a, b, column*205, -row*235)

    def vec(op, a, b, column):
        v = add('ShaderNodeVectorMath', column)
        v.operation = op
        connect(tree, v.inputs[0], a)
        connect(tree, v.inputs['Scale'] if op == 'SCALE' else v.inputs[1], b)
        return v.outputs['Value' if op == 'DOT_PRODUCT' else 'Vector']

    def power(color, exp, column):
        v = add('ShaderNodeGamma', column)
        connect(tree, v.inputs[0], color)
        v.inputs[1].default_value = exp
        return v.outputs[0]

    def lerp(a, b, value, column):
        mix = add('ShaderNodeMixRGB', column)
        for socket, item in zip(mix.inputs, (value, a, b)):
            connect(tree, socket, item)
        return mix.outputs[0]

    def ramp(x, low, high, column):
        f = add('ShaderNodeMapRange', column)
        f.interpolation_type = 'SMOOTHSTEP'
        f.clamp = True
        connect(tree, f.inputs[0], x)
        f.inputs[1].default_value, f.inputs[2].default_value = low, high
        return f.outputs[0]

    weights = []
    for i in range(4):
        attr = add('ShaderNodeAttribute', -22, 'Native vertex weights')
        attr.attribute_name = '_SOIL_'+str(i)
        rgb = add('ShaderNodeSeparateXYZ', -21)
        connect(tree, rgb.inputs[0], attr.outputs['Color'])
        weights.extend(rgb.outputs[:3])
        weights.append(attr.outputs['Alpha'])

    ink = add('ShaderNodeCombineXYZ', -20, 'Biome and sky tint')
    for s, w in zip(ink.inputs, weights[13:]):
        connect(tree, s, w)
    white = (1, 1, 1)
    black = (0, 0, 0)
    divisor = m('MAXIMUM', weights[0], 1/63, -20)
    dye = vec('SUBTRACT', white, ink.outputs[0], -19)
    dye = vec('SCALE', dye, m('DIVIDE', 1, divisor, -19), -18)
    dye = vec('MAXIMUM', black, vec('SUBTRACT', white, dye, -17), -16)

    # Grid coordinates are local to the exported root. A different camera
    # does not change alignment at tile boundaries or at negative coordinates.
    coord = add('ShaderNodeTexCoord', -22)
    flat = vec('MULTIPLY', coord.outputs['Object'], (1, -1, 0), -21)
    x, z = frame['origin']
    world = vec('ADD', flat, (x, z, 0), -20)
    grids = {}
    colors = []
    for layer, image in zip(frame['groundMix'], images):
        size = layer['side']
        if size not in grids:
            grids[size] = vec('SCALE', world, 1/size, -19)
        tex = node(tree, 'ShaderNodeTexImage', -3490, -len(colors)*370, image.name)
        tex.image = image
        tex.extension = 'REPEAT'
        connect(tree, tex.inputs['Vector'], grids[size])
        colors.append(tex.outputs[0])
    warm = (1, 226/255, 205/255)
    colors.extend([vec('MULTIPLY', colors[i], warm, -16) for i in (1, 2)])

    # Fade detail as the footprint grows. Cycles has no raster dFdx;
    # estimate one pixel on the ground using the captured projection.
    cam = add('ShaderNodeCameraData', -22)
    step = 2 / max(1, abs(frame['projection'][0])*frame['size'][0])
    pixel = m('MULTIPLY', cam.outputs['View Distance'], step, -21)
    parts = []
    for freq, amount, near, far in ((1.45,.67,.16,.45), (5.25,.42,.05,.155), (17.5,.30,.018,.054)):
        noise = add('ShaderNodeTexNoise', -19, 'Ground microstructure')
        noise.noise_dimensions = '2D'
        noise.inputs['Scale'].default_value = freq
        noise.inputs['Detail'].default_value = 0
        connect(tree, noise.inputs['Vector'], world)
        fade = m('SUBTRACT', 1, ramp(pixel, near, far, -18), -17)
        grain = m('SUBTRACT', noise.outputs[0], .5, -17)
        parts.append(m('MULTIPLY', m('MULTIPLY', grain, amount, -16), fade, -15))
    shift = m('ADD', m('ADD', parts[0], parts[1], -14), parts[2], -13)

    def blend(c, w, bias, start, tint=None):
        relief = vec('DOT_PRODUCT', c, (.25,.5,.25), start)
        relief = m('SUBTRACT', relief, .35, start+1)
        relief = m('MINIMUM', m('MAXIMUM', relief, -.23, start+2), .23, start+3)
        delta = m('ADD', m('MULTIPLY', shift, bias, start+4), m('MULTIPLY', relief, .95, start+4), start+5)
        edge = m('MULTIPLY', w, m('SUBTRACT', 1, w, start+2), start+3)
        a = m('ADD', w, m('MULTIPLY', edge, delta, start+6), start+7)
        if profile == 1:
            a = m('MULTIPLY', a, m('MULTIPLY', a, a, start+8), start+9)
        elif profile == 2:
            slope = m('MULTIPLY', a, 1.5, start+8)
            a = m('MULTIPLY', m('MULTIPLY', a, a, start+8), m('SUBTRACT', 2.5, slope, start+9), start+10)
        else:
            slope = m('MULTIPLY', a, .4, start+8)
            a = m('MULTIPLY', a, m('ADD', .6, slope, start+9), start+10)
        if tint is not None:
            c = vec('MULTIPLY', c, tint, start+6)
        return vec('SCALE', vec('MULTIPLY', c, c, start+10), a, start+11), a

    def accumulate(parts, column):
        # A balanced tree keeps the shader stack bounded.
        while len(parts) > 1:
            next_parts = []
            for j in range(0, len(parts)-1, 2):
                c, a = parts[j]
                d, b = parts[j+1]
                next_parts.append((vec('ADD', c, d, column), m('ADD', a, b, column)))
            if len(parts)%2:
                next_parts.append(parts[-1])
            parts = next_parts
            column += 1
        color, alpha = parts[0]
        inv = m('DIVIDE', 1, m('MAXIMUM', alpha, .00001, column), column+1)
        return vec('SCALE', color, inv, column+2)

    bias = (-1,.7,-.4,-.7,1,.85,0,0,0,.93,.93,.7,-.4)
    soil = accumulate([blend(colors[i], weights[i], bias[i], -12, dye if i == 0 else None)
                       for i in (0,1,2,3,4,5,9,10,11,12)], 0)
    soil = power(soil, .5, 7)
    road = accumulate([(vec('SCALE', colors[i], weights[i], -11), weights[i]) for i in (6,7,8)], -10)
    paved = m('ADD', weights[6], m('ADD', weights[7], weights[8], -12), -11)
    strength = ramp(paved, .72, 1, -6)
    for i in range(3):
        which = add('ShaderNodeMath', -7)
        which.operation = 'COMPARE'
        connect(tree, which.inputs[0], group_input.outputs[0])
        which.inputs[1].default_value = 1+i
        which.inputs[2].default_value = .1
        road = lerp(road, colors[6+i], m('MULTIPLY', strength, which.outputs[0], -5), -4+i)
    road = vec('MULTIPLY', road, (180/255,182/255,180/255), -1)
    mixed = accumulate([blend(soil, m('SUBTRACT', 1, paved, 7), -.65, 8),
                        blend(road, paved, .65, 8)], 20)
    connect(tree, output.inputs[0], power(mixed, 1.1, 24))
    output.location = (5200, 0)
    return tree


def prepare_soil(frame, root):
    if 'groundMix' not in frame:
        return
    images = soil_images(frame, root)
    groups, users = {}, {}
    for mat in list(bpy.data.materials):
        tag = mat.get("gameGroundMix")
        if not tag:
            continue
        if tag in users:
            mat.user_remap(users[tag])
            bpy.data.materials.remove(mat)
            continue
        users[tag] = mat
        profile = tag & 3
        if profile not in groups:
            groups[profile] = soil_group(frame, images, profile)
        mat.name = "Terrain / Blended ground "+str(tag)
        t = mat.node_tree
        bsdf = next(n for n in t.nodes if n.type == 'BSDF_PRINCIPLED')
        ground = node(t, 'ShaderNodeGroup', bsdf.location.x-340, bsdf.location.y+210, 'Native terrain')
        ground.node_tree = groups[profile]
        ground.inputs[0].default_value = tag >> 2
        connect(t, bsdf.inputs["Base Color"], ground.outputs[0])
        bsdf.inputs["Alpha"].default_value = 1


def materials(frame, root):
    prepare_soil(frame, root)
    snow = snow_materials(frame, root)
    masks = frame.get('leafMasks', {})
    images = {}
    if masks:
        leaf_density()
    lightmap = light_table(frame)
    if frame.get('water', {}).get('quality', 0) > 0 and frame['water']['profiles']:
        water_depth()
    coverage = {}
    # The glTF importer exposes AO on an unconnected glTF Settings node.
    for material in bpy.data.materials:
        t = material.node_tree
        if not t:
            continue
        if material.get("gameGrass"):
            grass_shader(material, frame, lightmap)
            continue
        if 'gameWater' in material:
            water_shader(material, frame, root, images, lightmap)
            continue
        bsdf = next((n for n in t.nodes if n.type == 'BSDF_PRINCIPLED'), None)
        ao = next((n.inputs.get("Occlusion") for n in t.nodes
                   if n.type == 'GROUP' and n.inputs.get("Occlusion") and n.inputs["Occlusion"].is_linked), None)
        gain = material.get("gameDiffuseGain", 1)
        thin = bool(bsdf and material.get("gameCutout") and thin_cutout(bsdf, coverage))
        if bsdf and material.get("gameCutout"):
            material["gameThinCutout"] = thin
        if bsdf and material.get("gamePhong", False):
            # Phong adds specular independently of diffuse. Treating its peak as
            # Fresnel F0 in Cycles otherwise turns saturated tints into mirrors.
            ior = bsdf.inputs["IOR"]
            if not ior.is_linked:
                ior.default_value = min(ior.default_value, 1.55)
            leaf = 'gameLeafTexture' in material
            if thin and not leaf:
                # Importer colour factors on masked decorations are display RGB.
                for factor in t.nodes:
                    if factor.label == 'Color Factor':
                        for socket in factor.inputs:
                            if socket.type == 'RGBA' and not socket.is_linked:
                                rgba = socket.default_value
                                socket.default_value = tuple(c ** 2.2 for c in rgba[:3]) + (rgba[3],)
            if thin:
                # Thin masked Phong faces have no dielectric sky reflection in the client.
                spec = bsdf.inputs["Specular IOR Level"]
                for link in list(spec.links):
                    t.links.remove(link)
                spec.default_value = 0
                ior.default_value = 1
            # Approximate the native tint response in Cycles. Compress intensity
            # only, preserving channel ratios and retaining the raw gain for edits.
            peak = material["gameDiffusePeak"]
            # Foliage already carries the linear gain from the game material.
            if peak > 0 and not leaf:
                gain /= math.sqrt(peak)
        if bsdf and 'gameLeafTexture' in material:
            levels = masks.get(str(material['gameLeafTexture']))
            leaf_mask(t, bsdf, levels, frame, root, images)
        if bsdf and material.get("gameCutout") and material.use_backface_culling:
            # Cycles ignores glTF's viewport backface flag. Apply it to both the
            # alpha cutout and the independent glow pass on single-sided cards.
            x, y = bsdf.location
            geom = node(t, 'ShaderNodeNewGeometry', x-950, y-450, 'Face orientation')
            front = math_node(t, 'SUBTRACT', 1, geom.outputs['Backfacing'], x-730, y-450)
            alpha = bsdf.inputs['Alpha']
            mask = alpha.links[0].from_socket if alpha.is_linked else alpha.default_value
            connect(t, alpha, math_node(t, 'MULTIPLY', mask, front, x-500, y-450))
        if bsdf and gain != 1:
            base = bsdf.inputs["Base Color"]
            scale = node(t, 'ShaderNodeVectorMath', bsdf.location.x-455, bsdf.location.y+255, 'Instance tint')
            scale.operation = 'SCALE'
            connect(t, scale.inputs[0], base.links[0].from_socket if base.is_linked else base.default_value[:3])
            scale.inputs['Scale'].default_value = gain
            connect(t, base, scale.outputs[0])
        if bsdf:
            biome_tint(t, bsdf, material)
            if snow and not material.get('gameDisableSnow'):
                if 'gameSnowTint' in material:
                    snow_tint_shader(t, bsdf, material['gameSnowTint'])
                else:
                    snow_shader(t, bsdf, snow[material.name.startswith("Terrain ")])
        if bsdf and ao is not None:
            base = bsdf.inputs["Base Color"]
            mix = node(t, "ShaderNodeMixRGB", bsdf.location.x-240, bsdf.location.y+170, "Baked occlusion")
            mix.blend_type = 'MULTIPLY'
            mix.inputs[0].default_value = 1
            connect(t, mix.inputs[1], base.links[0].from_socket if base.is_linked else base.default_value[:])
            connect(t, mix.inputs[2], ao.links[0].from_socket)
            connect(t, base, mix.outputs[0])
        if bsdf:
            ambient(t, bsdf, frame, lightmap, material.name.startswith("Terrain "), thin, "gameLeafTexture" in material)


def grade(t, image, frame):
    n = frame.get("gradeSize", 0)
    if not n:
        return image
    # The game samples a 3D colour table after bloom, in display space.
    # Place the blue slices side by side. Two bilinear lookups and a mix
    # reproduce GL_LINEAR with CLAMP_TO_EDGE on all three axes.
    values = np.asarray(frame["gradeRGB"], dtype=np.float32).reshape(n, n, n, 3)
    pixels = np.ones((n, n, n, 4), dtype=np.float32)
    pixels[:, :, :, :3] = values.transpose(1, 0, 2, 3) / 255
    lut = bpy.data.images.new("World / grading", n*n, n, float_buffer=True, alpha=False)
    lut.colorspace_settings.name = 'Non-Color'
    lut.pixels.foreach_set(pixels.ravel())
    lut.update()
    lut.pack()
    tex = node(t, 'CompositorNodeImage', 3320, 1050, 'Captured colour table')
    tex.image = lut
    gamma = 'ShaderNodeGamma' if bpy.app.version >= (5, 0, 0) else 'CompositorNodeGamma'
    enc = node(t, gamma, 2160, 150)
    connect(t, enc.inputs[0], image)
    enc.inputs[1].default_value = 1 / 2.2
    axes = node(t, 'CompositorNodeSeparateColor', 2360, 150)
    connect(t, axes.inputs[0], enc.outputs[0])
    def coord(index):
        y = 540 - 300*index
        u = math_node(t, 'MAXIMUM', axes.outputs[index], .5/n, 2560, y)
        return math_node(t, 'MINIMUM', u, 1-.5/n, 2760, y)
    r, g, b = map(coord, range(3))
    z = math_node(t, 'MULTIPLY', b, n, 2960, -120)
    z = math_node(t, 'SUBTRACT', z, .5, 3150, -120)
    low = math_node(t, 'FLOOR', z, 0, 3340, 100)
    high = math_node(t, 'CEIL', z, 0, 3340, -150)
    frac = math_node(t, 'SUBTRACT', z, low, 3540, -400)
    def sample(index, y):
        u = math_node(t, 'ADD', r, index, 3540, y)
        u = math_node(t, 'DIVIDE', u, n, 3730, y)
        uv = node(t, 'CompositorNodeCombineColor', 3920, y)
        connect(t, uv.inputs[0], u)
        connect(t, uv.inputs[1], g)
        uv.inputs[2].default_value = 1
        uv.inputs[3].default_value = 1
        lookup = node(t, 'CompositorNodeMapUV', 4140, y)
        connect(t, lookup.inputs[0], tex.outputs[0])
        connect(t, lookup.inputs[1], uv.outputs[0])
        return lookup.outputs[0]
    a, b = sample(low, 500), sample(high, -50)
    if bpy.app.version >= (5, 0, 0):
        blend = node(t, 'ShaderNodeMix', 4360, 320)
        blend.data_type = 'RGBA'
        connect(t, blend.inputs[0], frac)
        connect(t, blend.inputs[6], a)
        connect(t, blend.inputs[7], b)
        value = blend.outputs[2]
    else:
        blend = node(t, 'CompositorNodeMixRGB', 4360, 320)
        connect(t, blend.inputs[0], frac)
        connect(t, blend.inputs[1], a)
        connect(t, blend.inputs[2], b)
        value = blend.outputs[0]
    dec = node(t, gamma, 4590, 260)
    connect(t, dec.inputs[0], value)
    dec.inputs[1].default_value = 2.2
    return dec.outputs[0]


def compositor(scene, frame):
    layer = scene.view_layers[0]
    layer.use_pass_z = True
    layer.aovs.add().name = 'Game glow'
    layer.update_render_passes()
    if bpy.app.version >= (5, 0, 0):
        scene.view_layers[0].use_pass_position = True
    if hasattr(scene, 'compositing_node_group'):
        t = bpy.data.node_groups.new('Game / Post', 'CompositorNodeTree')
        scene.compositing_node_group = t
        t.interface.new_socket(name="Image", in_out='OUTPUT', socket_type='NodeSocketColor')
        output = node(t, 'NodeGroupOutput', 2420, 100)
    else:
        scene.use_nodes = True
        t = scene.node_tree
        t.nodes.clear()
        output = node(t, 'CompositorNodeComposite', 2420, 100)
    layers = node(t, 'CompositorNodeRLayers', -2400, 300)
    split = node(t, 'CompositorNodeSeparateColor', -2100, 600)
    connect(t, split.inputs[0], layers.outputs['Image'])
    combine = node(t, 'CompositorNodeCombineColor', 1920, 100)
    combine.inputs[3].default_value = 1
    m = lambda *args: math_node(t, *args)
    fog = frame.get("fog")
    if fog and fog[18] > 0:
        depth = layers.outputs['Depth']
        d = m('SUBTRACT', depth, fog[15], -2100, -580)
        dist = m('MAXIMUM', d, 0, -1900, -580)
        density = m('MULTIPLY', dist, -fog[11]*fog[17], -1700, -580)
        if layers.outputs.get('Position') and hasattr(bpy.types, 'ShaderNodeSeparateXYZ') and bpy.app.version >= (5, 0, 0):
            # Height integral used by the world fog shader, relative to the captured viewpoint.
            axes = node(t, 'ShaderNodeSeparateXYZ', -4200, -1170, 'World position')
            connect(t, axes.inputs[0], layers.outputs['Position'])
            relative = [m('SUBTRACT', axes.outputs[i], scene.camera.location[i], -3980, -1100-225*i)
                        for i in range(3)]
            exponent = m('MULTIPLY', relative[2], fog[16], -3780, -730)
            bounded = m('MINIMUM', m('MAXIMUM', exponent, -32, -3590, -730), 32, -3390, -730)
            # (1 - exp(-t))/t tends to 1 at the horizon.
            negative = m('MULTIPLY', bounded, -1, -3200, -730)
            numerator = m('SUBTRACT', 1, m('POWER', math.e, negative, -3000, -730), -2800, -730)
            integral = m('DIVIDE', numerator, bounded, -2600, -730)
            small = m('LESS_THAN', m('ABSOLUTE', bounded, 0, -3180, -980), .0001, -2970, -980)
            exact = m('MULTIPLY', integral, m('SUBTRACT', 1, small, -2760, -980), -2390, -780)
            density = m('MULTIPLY', density, m('ADD', exact, small, -2190, -810), -1700, -1110)
            sun = xyz(fog[12:15])
            terms = [m('MULTIPLY', relative[i], sun[i], -3750, -1110-225*i) for i in range(3)]
            dot = m('ADD', m('ADD', terms[0], terms[1], -3550, -1150), terms[2], -3350, -1220)
            alignment = m('DIVIDE', dot, depth, -3150, -1220)
            alignment.node.use_clamp = True
            cone = m('POWER', alignment, fog[19], -2940, -1220)
            start = m('SUBTRACT', dist, fog[3], -1960, -1420)
            scattering = m('DIVIDE', start, max(.1, fog[3]), -1750, -1420)
            scattering.node.use_clamp = True
            inscatter = m('MULTIPLY', cone, scattering, -1520, -1410)
        else:
            inscatter = 0.0
        ext = m('POWER', math.e, density, -1500, -580)
        fog_weight = m('MULTIPLY', m('SUBTRACT', 1, ext, -1300, -580), fog[18], -1100, -580)
        # The sky already includes its own fog pass.
        weight = m('MULTIPLY', fog_weight, m('LESS_THAN', depth, 7999, -1100, -820), -900, -580)
        fade = m('DIVIDE', dist, max(.01, fog[7]), -1660, -840)
        fade.node.use_clamp = True
    for i, y in enumerate((800, 250, -300)):
        color = split.outputs[i]
        if fog and fog[18] > 0:
            fc = m('MULTIPLY', fade, fog[4+i]-fog[i], -1060, y)
            target = m('ADD', fc, fog[i], -850, y)
            if fog[8+i] > 0:
                glow = m('MULTIPLY', inscatter, fog[8+i], -1060, y-225)
                target = m('ADD', target, glow, -850, y-225)
            delta = m('SUBTRACT', target, color, -640, y)
            color = m('ADD', color, m('MULTIPLY', delta, weight, -430, y), -220, y)
        # Native exposure bias, filmic curve and white point, evaluated per channel.
        x = m('MULTIPLY', color, 3, 0, y)
        ax = m('MULTIPLY', x, .15, 200, y)
        def polynomial(b, c, row):
            bx = m('ADD', ax, b, 400, row)
            return m('ADD', m('MULTIPLY', x, bx, 600, row), c, 800, row)
        ratio = m('DIVIDE', polynomial(.05, .004, y), polynomial(.5, .06, y-230), 1000, y)
        linear = m('MULTIPLY', m('SUBTRACT', ratio, .02/.30, 1200, y), 1.379, 1400, y)
        connect(t, combine.inputs[i], linear)

    # Approximate the four downsampled bloom buffers at the captured resolution.
    # Only the emissive pass bypasses the filmic curve. Highlights in the lit
    # scene (including the sky) must not contribute to this glow.
    # Blur in the display encoding of the game's bloom textures.
    gamma = 'CompositorNodeGamma' if bpy.app.version < (5, 0, 0) else 'ShaderNodeGamma'
    passes = []
    for index, radius in enumerate((0, 3, 8, 20, 48)):
        y = 1240 + 370 * index
        image = layers.outputs['Game glow']
        if radius:
            blur = node(t, 'CompositorNodeBlur', -1920, y, 'Bloom %d' % index)
            size = max(1, round(radius * frame['size'][1] / 1080))
            if blur.inputs.get('Type'):
                blur.inputs['Size'].default_value = (size, size)
            else:
                blur.size_x = blur.size_y = size
            connect(t, blur.inputs[0], image)
            image = blur.outputs[0]
        decoded = node(t, gamma, -1690, y)
        connect(t, decoded.inputs[0], image)
        decoded.inputs[1].default_value = 2.2
        image = decoded.outputs[0]
        split = node(t, 'CompositorNodeSeparateColor', -1480, y)
        connect(t, split.inputs[0], image)
        passes.append(split)
    # Calibration for the exposure of the imported emissive textures.
    brightness = BLOOM_GAIN
    # Roll very bright emissive cores towards white rather than clipping
    # individual RGB channels. Leave dim bulbs and the halo saturated.
    r, g, b = passes[0].outputs[:3]
    peak = m('MAXIMUM', m('MAXIMUM', r, g, -1200, 2620), b, -950, 2620)
    excess = m('SUBTRACT', peak, 1, -720, 2620)
    excess.node.use_clamp = True
    shoulder = m('MULTIPLY', excess, .08, -500, 2620)
    for i in range(3):
        y = 2250 - 400*i
        sharp, a, b, c, d = (p.outputs[i] for p in passes)
        pair1 = m('ADD', a, b, -1170, y)
        pair2 = m('ADD', c, d, -1170, y-180)
        average = m('MULTIPLY', m('ADD', pair1, pair2, -960, y), .25, -750, y)
        glow = m('MAXIMUM', sharp, average, -540, y)
        tone = combine.inputs[i].links[0].from_socket
        luminous = m('ADD', m('MULTIPLY', glow, brightness, -320, y), shoulder, -100, y)
        value = m('ADD', tone, luminous, 1620, 800-i*550)
        value.node.use_clamp = True
        connect(t, combine.inputs[i], value)
    if frame.get("gradeSize"):
        output.location.x = 4820
    connect(t, output.inputs[0], grade(t, combine.outputs[0], frame))


def group_tiles(scene, frame):
    # Keep one origin, camera and lighting rig for the entire map. Each region
    # can be hidden or appended separately without reparenting any mesh.
    import re
    root = scene.objects.get("Terrain")
    if not root or len(root.children) < 2:
        return
    size = int(root.get("tileSize", 128))
    ox, oz = frame["origin"]
    direct = {o for o in scene.collection.objects}
    groups = {}
    camera = scene.camera.location
    current = (ox + math.floor(camera.x / size)*size, oz + math.floor(-camera.y / size)*size)
    parent = bpy.data.collections.new("Map / Sectors")
    scene.collection.children.link(parent)

    def coordinates(x, z):
        return f"X{x} Z{z}"

    for obj in list(scene.objects):
        if obj not in direct or obj.type != 'MESH' or obj.get("gameGrassTemplate"):
            continue
        if obj.parent == root:
            match = re.fullmatch(r"Terrain X(-?\d+) Z(-?\d+)", obj.name)
        elif "gameGrassCount" in obj:
            match = re.fullmatch(r"Grass (-?\d+) (-?\d+)", obj.name)
        else:
            match = None
        if match:
            start = tuple(map(int, match.groups()))
        elif "gameLightUV" in obj:
            start = (ox + math.floor(obj.location.x / size)*size,
                     oz + math.floor(-obj.location.y / size)*size)
        else:
            continue
        if start not in groups:
            label = coordinates(*start)
            group = bpy.data.collections.new("Sector " + label)
            parent.children.link(group)
            group["gameXZ"] = list(start)
            group["tileSize"] = size
            if start == current:
                group.color_tag = 'COLOR_04'
            objects = bpy.data.collections.new("Objects " + label)
            group.children.link(objects)
            groups[start] = group, objects
        group, objects = groups[start]
        (group if match else objects).objects.link(obj)
        scene.collection.objects.unlink(obj)
    scene["Game sector size"] = size
    scene["Game camera sector"] = coordinates(*current)


def import_geometry(source):
    # Blender normally keeps every external glTF buffer as a separate RAM copy
    # until all meshes have been built. Map our immutable data parts read-only.
    # This is local to this import in the background Blender subprocess.
    loader = None
    if source.suffix.lower() == '.gltf':
        import mmap
        import re
        try:
            from io_scene_gltf2.io.imp.gltf2_io_gltf import glTFImporter
            if callable(getattr(glTFImporter, 'load_uri', None)):
                loader = glTFImporter
        except ImportError:
            pass
    if loader is not None:
        original = loader.load_uri

        def load_part(owner, uri):
            if re.fullmatch(r'data-\d+\.bin', uri) and Path(owner.filename).resolve() == source.resolve():
                with (source.parent / uri).open('rb') as part:
                    return memoryview(mmap.mmap(part.fileno(), 0, access=mmap.ACCESS_READ))
            return original(owner, uri)

        loader.load_uri = load_part
    try:
        if 'FINISHED' not in bpy.ops.import_scene.gltf(filepath=str(source), import_pack_images=True):
            raise RuntimeError("Scene import failed")
    finally:
        if loader is not None:
            loader.load_uri = original
    import gc
    gc.collect()


def main():
    if '--' in sys.argv:
        source, output = map(Path, sys.argv[sys.argv.index('--')+1:])
        root = output.parent
    else:
        # On retry the geometry and final blend are outside the capture directory.
        # The frame, including the snow sampler, is still next to this script.
        root = Path(__file__).resolve().parent
        source = (root / (root/'geometry.txt').read_text(encoding="utf-8").strip()).resolve()
        name = root / 'output.txt'
        output = (root.parent / Path(name.read_text(encoding='utf-8').strip()).name
                  if name.is_file() else source.with_suffix('.blend'))
        if output.suffix.lower() != '.blend':
            raise ValueError('Expected .blend output')
        if output.exists():
            raise FileExistsError(output)
    frame = json.loads((root/'frame.json').read_text(encoding="utf-8"))
    bpy.ops.wm.read_factory_settings(use_empty=True)
    import_geometry(source)
    scene = bpy.context.scene
    scene.render.engine = 'CYCLES'
    scene.cycles.samples = 64
    scene.cycles.use_denoising = True
    scene.cycles.max_bounces = 3
    # The captured irradiance already includes diffuse fill. The light tree
    # estimates inverse-square falloff and misses custom range-limited lights.
    scene.cycles.diffuse_bounces = 0
    scene.cycles.use_light_tree = False
    scene.cycles.light_sampling_threshold = 0
    scene.cycles.transparent_max_bounces = 32
    scene.view_settings.view_transform = 'Standard'
    scene.render.filepath = '//render_'
    rig = bpy.data.collections.new("Game / Camera and lights")
    scene.collection.children.link(rig)
    if 'nativeTicks' in frame:
        scene["Native ticks"] = frame["nativeTicks"]
    scene["World ticks"] = frame["ticks"]
    scene["Weather"] = frame["weather"]
    scene["Snow cover"] = 'snow' in frame
    bpy.data.texts.new("World state.json").write(json.dumps(frame, indent=2))
    game_camera(scene, frame, rig)
    environment(scene, frame, root)
    grass_instances(scene)
    materials(frame, root)
    lighting(frame, rig)
    compositor(scene, frame)
    group_tiles(scene, frame)
    bpy.ops.object.select_all(action='DESELECT')
    bpy.ops.file.pack_all()
    missing = [i.name for i in bpy.data.images if i.source == 'FILE' and not i.packed_file]
    if missing:
        raise RuntimeError(f"Unpacked images: {missing[:5]}")
    # The packed PNGs already live in the scene. Drop the decoded pixels of
    # clean images before writing, without touching generated or edited buffers.
    for image in bpy.data.images:
        if image.source == 'FILE' and image.packed_file and image.has_data and not image.is_dirty:
            image.buffers_free()
    # Blender's parallel compressor can queue several GiB of extra buffers on
    # a large world. Write directly to disk, especially for multipart glTF.
    if 'FINISHED' not in bpy.ops.wm.save_as_mainfile(filepath=str(output), compress=False):
        raise RuntimeError("Saving scene failed")


if __name__ == '__main__':
    main()
