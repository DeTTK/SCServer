package sz.compat;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import sz.compat.MapExportGlb.Texture;
import sz.compat.MapExportObjects.DiffuseSkin;
import sz.compat.MapExportObjects.Color;
import sz.compat.MapExportObjects.Mesh;
import sz.compat.MapExportObjects.Paint;

/** Flattens the native diffuse replacement, which reads a second UV set, into the glTF color texture. */
final class MapExportSkin {
    private MapExportSkin() {}

    record Pixels(Texture texture, ByteBuffer rgba) {
        int sample(double u, double v) {
            double x = (u - Math.floor(u)) * texture.width() - .5;
            double y = (v - Math.floor(v)) * texture.height() - .5;
            int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
            int ul = pixel(x0, y0), ur = pixel(x0+1, y0), bl = pixel(x0, y0+1), br = pixel(x0+1, y0+1);
            double s = x-x0, t = y-y0;
            int color = 0;
            for (int shift = 0; shift < 32; shift += 8) {
                double top = mix(channel(ul, shift), channel(ur, shift), s);
                double bottom = mix(channel(bl, shift), channel(br, shift), s);
                color |= (int) Math.round(mix(top, bottom, t)) << shift;
            }
            return color;
        }

        private int pixel(int x, int y) {
            int offset = (Math.floorMod(y, texture.height()) * texture.width() + Math.floorMod(x, texture.width())) * 4;
            return Byte.toUnsignedInt(rgba.get(offset)) << 16 | Byte.toUnsignedInt(rgba.get(offset+1)) << 8
                | Byte.toUnsignedInt(rgba.get(offset+2)) | Byte.toUnsignedInt(rgba.get(offset+3)) << 24;
        }
    }

    static BufferedImage bake(BufferedImage base, Pixels mask, Pixels replacement, Mesh mesh, DiffuseSkin skin, Color diffuse) {
        if (mesh.secondaryUv().length == 0) return null;
        float[] uv = mesh.vertices(), uv2 = mesh.secondaryUv();
        int[] indices = mesh.indices();
        int width = base.getWidth(), height = base.getHeight();
        for (int offset = 6; offset < uv.length; offset += 8) {
            if (uv[offset] < -.001 || uv[offset] > 1.001 || uv[offset+1] < -.001 || uv[offset+1] > 1.001) return null;
        }
        int[] colors = base.getRGB(0, 0, width, height, null, 0, width);
        var written = new java.util.BitSet(colors.length);
        for (int i = 0; i < indices.length; i += 3) {
            int a = indices[i], b = indices[i+1], c = indices[i+2];
            double ax = uv[a*8+6]*width, ay = uv[a*8+7]*height;
            double bx = uv[b*8+6]*width-ax, by = uv[b*8+7]*height-ay;
            double cx = uv[c*8+6]*width-ax, cy = uv[c*8+7]*height-ay;
            double det = bx*cy-by*cx;
            if (Math.abs(det) < 1e-8) continue;
            int x0 = Math.max(0, (int) Math.floor(ax+Math.min(0, Math.min(bx,cx))));
            int y0 = Math.max(0, (int) Math.floor(ay+Math.min(0, Math.min(by,cy))));
            int x1 = Math.min(width, (int) Math.ceil(ax+Math.max(0, Math.max(bx,cx))));
            int y1 = Math.min(height, (int) Math.ceil(ay+Math.max(0, Math.max(by,cy))));
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    int pos = y*width+x;
                    if (written.get(pos)) continue;
                    double dx = x+.5-ax, dy = y+.5-ay;
                    double wb = (dx*cy-dy*cx)/det, wc = (bx*dy-by*dx)/det, wa = 1-wb-wc;
                    if (wa < 0 || wb < 0 || wc < 0) continue;
                    double u = (wa*uv2[a*2]+wb*uv2[b*2]+wc*uv2[c*2])*skin.scale();
                    double v = (wa*uv2[a*2+1]+wb*uv2[b*2+1]+wc*uv2[c*2+1])*skin.scale();
                    int maskPixel = mask.sample((x+.5)/width, (y+.5)/height);
                    int shift = skin.mask().component() == 3 ? 24 : 0;
                    colors[pos] = color(colors[pos], replacement.sample(u,v), channel(maskPixel,shift)/255.0, diffuse);
                    written.set(pos);
                }
            }
        }
        if (written.isEmpty()) return null;
        base.setRGB(0, 0, width, height, colors, 0, width);
        return base;
    }

    static void paint(BufferedImage base, Pixels mask, int component, Color diffuse, Paint paint) {
        int width = base.getWidth(), height = base.getHeight();
        int[] row = new int[width];
        int shift = component == 3 ? 24 : (2-component)*8;
        for (int y = 0; y < height; y++) {
            base.getRGB(0,y,width,1,row,0,width);
            for (int x = 0; x < width; x++) {
                int pixel = mask.sample((x+.5)/width, (y+.5)/height);
                row[x] = blend(row[x], paint.color(), channel(pixel,shift)/255.0, paint.strength(), diffuse);
            }
            base.setRGB(0,y,width,1,row,0,width);
        }
    }

    static void terrainPaint(BufferedImage base, Paint paint, Color light, boolean preserveAlpha) {
        int width = base.getWidth(), height = base.getHeight();
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            base.getRGB(0,y,width,1,row,0,width);
            for (int x = 0; x < width; x++) {
                int src = row[x];
                double r = channel(src,16)*light.r()/255.0, g = channel(src,8)*light.g()/255.0, b = channel(src,0)*light.b()/255.0;
                double mask = channel(src,24)/255.0;
                double gray = .299*r+.587*g+.114*b;
                double t = Math.max(0,Math.min(1,(mask-.25)/.35));
                double desaturate = t*t*(3-2*t)*paint.strength();
                double blend = mask*paint.strength();
                row[x] = (preserveAlpha ? src & 0xff000000 : 0xff000000)
                    | byteColor(mix(mix(r,gray,desaturate),paint.color().r(),blend)) << 16
                    | byteColor(mix(mix(g,gray,desaturate),paint.color().g(),blend)) << 8
                    | byteColor(mix(mix(b,gray,desaturate),paint.color().b(),blend));
            }
            base.setRGB(0,y,width,1,row,0,width);
        }
    }

    private static int byteColor(double value) { return (int) Math.round(255*Math.max(0,Math.min(1,value))); }

    private static int color(int src, int dst, double mask, Color diffuse) {
        return blend(src, new Color((float)linear(dst,16), (float)linear(dst,8), (float)linear(dst,0)), mask,
            channel(dst,24)/255.0, diffuse);
    }

    private static int blend(int src, Color dst, double mask, double alpha, Color diffuse) {
        double r = linear(src,16)*diffuse.r(), g = linear(src,8)*diffuse.g(), b = linear(src,0)*diffuse.b();
        double gray = .299*r+.587*g+.114*b;
        double t = Math.max(0,Math.min(1,(mask-.25)/.35));
        double desaturate = t*t*(3-2*t)*alpha;
        return src & 0xff000000
            | srgb(mix(mix(r,gray,desaturate),dst.r(),mask*alpha)) << 16
            | srgb(mix(mix(g,gray,desaturate),dst.g(),mask*alpha)) << 8
            | srgb(mix(mix(b,gray,desaturate),dst.b(),mask*alpha));
    }

    private static double mix(double a, double b, double amount) { return a+(b-a)*amount; }
    private static int channel(int color, int shift) { return (color >>> shift) & 255; }
    private static double linear(int color, int shift) { return Math.pow(channel(color,shift)/255.0,2.2); }
    private static int srgb(double linear) { return (int) Math.round(255*Math.pow(linear,1/2.2)); }
}
