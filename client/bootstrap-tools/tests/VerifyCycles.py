"""Run in Blender with -b path/to/scene.blend --disable-autoexec --python-exit-code 1 -P VerifyCycles.py."""
import json
import math
import bpy

scene = bpy.context.scene
frame = json.loads(bpy.data.texts["World state.json"].as_string())
assert scene.render.engine == "CYCLES" and scene.camera
assert scene.world.node_tree
assert scene["Weather"] == frame["weather"]
assert scene["World ticks"] == frame["ticks"]
assert scene["Native ticks"] == frame["nativeTicks"]
assert abs((frame["nativeTicks"] / 160000 + 1/24) * 24000 - frame["ticks"]) <= .51
assert list(frame["size"]) == [scene.render.resolution_x, scene.render.resolution_y]
assert math.isclose(scene.camera.data.lens, abs(frame['projection'][0])*18, rel_tol=1e-5)
assert not bpy.utils.blend_paths(absolute=True, packed=False)
assert all(i.packed_file for i in bpy.data.images if i.source == 'FILE')
assert bpy.data.images['World / sky'].packed_file
assert list(bpy.data.images['World / lightmap'].size) == [16, 16]
assert len(frame["lightmap"]) == 16*16*3
winter = 'snow' in frame
assert bool(scene['Snow cover']) == winter
snow_image = bpy.data.images.get('World / snow')
if winter:
    state = frame['snow']
    assert state['resource'] and len(state['tint']) == 3
    assert snow_image and snow_image.packed_file and snow_image.colorspace_settings.name == 'Non-Color'
    assert list(snow_image.size) == [state['width'], state['height']]
    for group in bpy.data.node_groups:
        if group.name in ('Snow / Blocks', 'Snow / Models'):
            assert all(link.is_valid for link in group.links)
            assert any(n.label == 'Captured snow cover' and n.image == snow_image for n in group.nodes)
            assert any(n.type == 'GROUP_OUTPUT' and n.inputs['Color'].is_linked for n in group.nodes)
else:
    assert not snow_image
for mesh in bpy.data.meshes:
    for key in ('_SNOW', '_SNOW_TINT'):
        if key in mesh.attributes:
            assert winter and mesh.attributes[key].domain == 'POINT'
    for mat in mesh.materials:
        if not mat or not mat.node_tree:
            continue
        nodes = mat.node_tree.nodes
        layers = [n for n in nodes if n.type == 'GROUP' and n.node_tree and n.node_tree.name.startswith('Snow / ')]
        if not winter or mat.get('gameDisableSnow') or 'gameWater' in mat or mat.get('gameGrass'):
            assert not layers
        elif 'gameSnowTint' in mat:
            assert not layers and '_SNOW_TINT' in mesh.attributes
            assert any(n.type == 'ATTRIBUTE' and n.attribute_name == '_SNOW_TINT' for n in nodes)
            assert any(n.label == 'Branch tint' and n.outputs[0].is_linked for n in nodes)
        elif any(n.type == 'BSDF_PRINCIPLED' for n in nodes):
            terrain = mesh.name.startswith('Terrain ')
            assert len(layers) == 1 and layers[0].outputs['Color'].is_linked, mat.name
            assert layers[0].node_tree.name == ('Snow / Blocks' if terrain else 'Snow / Models')
            if terrain:
                assert '_SNOW' in mesh.attributes
assert len(bpy.data.lights) == 1 + sum(
    max(lamp[k]) > 0 for lamp in frame["lights"] for k in ("color", "ambient"))
assert any(light.type == "SUN" for light in bpy.data.lights)
assert any(len(m.uv_layers) > 1 for m in bpy.data.meshes if m.name.startswith("Terrain "))
assert any(aov.name == 'Game glow' and aov.is_valid for aov in scene.view_layers[0].aovs)
for obj in scene.objects:
    if obj.type != 'MESH' or obj.data.name.startswith("Terrain "):
        continue
    if obj.get("gameGrassTemplate"):
        assert obj.hide_render and obj.hide_get()
        assert obj.active_material.get("gameGrass")
        nodes = obj.active_material.node_tree.nodes
        assert any(n.label == "Grass atlas" and n.image.packed_file for n in nodes)
        assert {n.attribute_name for n in nodes if n.type == 'ATTRIBUTE' and n.attribute_type == 'INSTANCER'} == {
            "_LIGHT", "_BIOME", "_TINT", "_GROUND"}
        continue
    if "gameGrassCount" in obj:
        assert len(obj.data.vertices) == obj["gameGrassCount"] > 0
        assert obj.modifiers["Grass LOD 0"].node_group
        for key in ("_ROTATION", "_W", "_SCALE", "_LIGHT", "_BIOME", "_TINT", "_GROUND"):
            assert obj.data.attributes[key].domain == 'POINT'
        continue
    u, v, pad = obj['gameLightUV']
    assert pad == 0
    assert all(0 < x < 1 and (x*16)%1 == .5 for x in (u, v))
    for slot in obj.material_slots:
        key = slot.material.get('gameBiomeAttribute') if slot.material else None
        if key:
            assert len(obj[key]) == 3 and all(math.isfinite(v) and v >= 0 for v in obj[key])
# Tile grouping never breaks the imported hierarchy, even after saving and reopening.
tiles = [o for o in scene.objects if o.type == 'MESH' and o.data.name.startswith("Terrain ")]
if "Game sector size" in scene:
    sectors = bpy.data.collections['Map / Sectors'].children
    assert len({tuple(c['gameXZ']) for c in sectors}) == len(sectors)
    assert all(c['tileSize'] == scene["Game sector size"] for c in sectors)
    grouped = {obj for c in sectors for obj in c.all_objects}
    assert grouped == {o for o in scene.objects if o.type == 'MESH' and not o.get("gameGrassTemplate")}
    assert all(o.parent == scene.objects.get("Terrain") for o in tiles)
if 'groundMix' in frame:
    layers = [i for i in bpy.data.images if i.name.startswith('Ground / ')]
    assert len(layers) == len(frame['groundMix']) == 11
    assert all(i.packed_file and i.colorspace_settings.name == 'Non-Color' for i in layers)
    users = [o for o in tiles if any(m and m.get('gameGroundMix') for m in o.data.materials)]
    assert users
    channels = {f'_SOIL_{i}' for i in range(4)}
    for t in users:
        assert all(t.data.attributes[a].domain == 'POINT' for a in channels)
    for m in bpy.data.materials:
        if m.get('gameGroundMix'):
            ground = next(n for n in m.node_tree.nodes if n.label == 'Native terrain')
            assert ground.outputs[0].is_linked
            assert channels.issubset({n.attribute_name for n in ground.node_tree.nodes if n.type == 'ATTRIBUTE'})
if "Grass instances" in scene:
    deps = bpy.context.evaluated_depsgraph_get()
    assert sum(1 for inst in deps.object_instances if inst.is_instance and inst.parent and
               inst.parent.get("gameGrassCount")) == scene["Grass instances"]
if 'gradeSize' in frame:
    n = frame['gradeSize']
    assert len(frame['gradeRGB']) == 3*n**3
    lut = bpy.data.images['World / grading']
    assert list(lut.size) == [n*n, n] and lut.packed_file
for material in bpy.data.materials:
    if 'gameWater' in material:
        water = frame['water']
        profile = water['profiles'][material['gameWater']]
        nodes = material.node_tree.nodes
        labels = {n.label for n in nodes}
        assert 'Water normal' in labels and 'Water reflectivity' in labels
        assert ('Depth fade' in labels) == (water['quality'] > 0)
        assert ('Distance fade' in labels) == (water['quality'] == 0)
        assert ('Scene reflections' in labels) == (water['quality'] > 1)
        if material['gameWater'] == 'terrain':
            assert 'Underwater' in labels
        for label, name, count in zip(('Small waves', 'Large waves', 'Wave noise'), profile['maps'], (2, 2, 1)):
            maps = [n for n in nodes if n.label == label]
            assert len(maps) == count
            for tex in maps:
                assert tex.image.name == name and tex.image.packed_file
                assert tex.image.colorspace_settings.name == 'Non-Color'
                assert list(tex.image.size) == water['textures'][name]
                assert tex.inputs[0].is_linked and tex.outputs[0].is_linked
        if water['quality'] > 0:
            for obj in scene.objects:
                if obj.type == 'MESH' and any(slot.material == material for slot in obj.material_slots):
                    depth = obj.data.attributes['Water depth']
                    assert depth.domain == 'POINT' and any(v.value > 0 for v in depth.data)
    if 'gameLeafTexture' in material:
        levels = frame.get('leafMasks', {}).get(str(material['gameLeafTexture']), [])
        nodes = material.node_tree.nodes
        layers = [node for node in nodes if node.label == 'Native foliage coverage']
        assert len(layers) == len(levels)
        for node, (name, w, h) in zip(layers, levels):
            assert node.image.packed_file and list(node.image.size) == [w, h]
            assert node.image.name == name and node.outputs[0].is_linked
        if material.get("gamePhong") and material['gameDiffusePeak'] > 1:
            scale = next(n for n in nodes if n.label == 'Instance tint')
            assert math.isclose(scale.inputs['Scale'].default_value, material['gameDiffuseGain'], rel_tol=1e-6)
        if levels:
            assert any(n.label == 'Distance to current camera' for n in nodes)
            assert any(n.label == 'Leaf orientation' for n in nodes)
    if 'gameDiffuseGain' in material:
        assert material['gameDiffuseGain'] == max(1, material['gameDiffusePeak'])
    if material.get("gameBiomeAttribute") or material.get("gameCutout"):
        nodes = material.node_tree.nodes
        if material.get("gameBiomeAttribute"):
            mask = next(n for n in nodes if n.label == 'Biome mask')
            source = mask.inputs[0].links[0].from_socket
            assert source.name == 'Alpha' and source.node.image.alpha_mode == 'CHANNEL_PACKED'
            assert any(n.type == 'ATTRIBUTE' and n.attribute_type == 'OBJECT' and
                       n.attribute_name == material["gameBiomeAttribute"] for n in nodes)
        if material.get("gameThinCutout") and material.get("gamePhong"):
            bsdf = next(n for n in nodes if n.type == 'BSDF_PRINCIPLED')
            spec = bsdf.inputs["Specular IOR Level"]
            assert not spec.is_linked and spec.default_value == 0
            if material.use_backface_culling:
                assert any(n.label == 'Face orientation' for n in nodes)
            if any(n.type == 'OUTPUT_AOV' for n in nodes):
                assert any(n.label == 'Cutout glow' for n in nodes)
print("Cycles scene validated", frame["origin"], frame["ticks"], frame["weather"],
      len(bpy.data.lights), "lights,", len(bpy.data.images), "images")
