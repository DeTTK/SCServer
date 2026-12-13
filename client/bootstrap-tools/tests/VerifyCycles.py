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
assert len(bpy.data.lights) == 1 + sum(
    max(lamp[k]) > 0 for lamp in frame["lights"] for k in ("color", "ambient"))
assert any(light.type == "SUN" for light in bpy.data.lights)
assert any(len(m.uv_layers) > 1 for m in bpy.data.meshes if m.name.startswith("Terrain "))
print("Cycles scene validated", frame["origin"], frame["ticks"], frame["weather"],
      len(bpy.data.lights), "lights,", len(bpy.data.images), "images")
