package io.github.worldautofish.cloud;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Turns the pixels of a screenshot into a file to upload: scaled down to a maximum width, then
 * JPEG; PNG when this Java runtime cannot write JPEG. Pure computation, but slow for a full
 * screen: call it on a worker thread, never the game thread ({@link CloudLink#uploadScreenshot}
 * does that by itself).
 */
public final class ScreenshotEncoder {
   /** The protocol's limits: at most 1280 pixels wide, JPEG quality 0.8, at most 3 MB. */
   public static final int MAX_WIDTH = 1280;
   public static final float QUALITY = 0.8F;
   public static final int MAX_BYTES = 3 * 1024 * 1024;
   private static final int MIN_WIDTH = 160;
   private static final float[] LOWER_QUALITIES = {0.6F, 0.4F};
   /** Tests switch JPEG off to exercise the fallback. */
   static volatile boolean jpegAllowed = true;
   /** Set when this Java runtime turned out to have no usable image classes, so they are not tried again. */
   private static volatile boolean jpegMissing;

   /** An encoded picture: its bytes, "image/jpeg" or "image/png", and its size in pixels after scaling. */
   public record Picture(byte[] bytes, String contentType, int width, int height) {
   }

   private ScreenshotEncoder() {
   }

   /** {@link #encode(int[], int, int, int, float, int)} with the protocol's limits. */
   public static Picture encode(int[] rgb, int width, int height) throws IOException {
      return encode(rgb, width, height, MAX_WIDTH, QUALITY, MAX_BYTES);
   }

   /**
    * Encodes a picture given as one 0xRRGGBB int per pixel, row by row from the top. It is scaled
    * down (never up) to {@code maxWidth}, and made smaller again (lower quality, then half the
    * size) until it fits {@code maxBytes}.
    *
    * @throws IllegalArgumentException when the size and the pixel array do not fit together
    * @throws IOException when the picture cannot be made small enough
    */
   public static Picture encode(int[] rgb, int width, int height, int maxWidth, float quality, int maxBytes) throws IOException {
      if (rgb == null || width <= 0 || height <= 0 || (long)width * height > rgb.length) {
         throw new IllegalArgumentException("the picture's size does not match its pixels");
      }
      int w = width;
      int h = height;
      int[] pixels = rgb;
      if (maxWidth > 0 && w > maxWidth) {
         int newHeight = Math.max(1, (int)Math.round((double)h * maxWidth / w));
         pixels = scale(pixels, w, h, maxWidth, newHeight);
         w = maxWidth;
         h = newHeight;
      }
      while (true) {
         Picture picture = encodeOnce(pixels, w, h, quality, maxBytes);
         if (picture != null) {
            return picture;
         }
         if (w / 2 < MIN_WIDTH) {
            throw new IOException("the screenshot cannot be made smaller than " + maxBytes + " bytes");
         }
         int newWidth = w / 2;
         int newHeight = Math.max(1, h / 2);
         pixels = scale(pixels, w, h, newWidth, newHeight);
         w = newWidth;
         h = newHeight;
      }
   }

   /** One size, several qualities; null when nothing fits. */
   private static Picture encodeOnce(int[] pixels, int w, int h, float quality, int maxBytes) {
      if (jpegAllowed && !jpegMissing) {
         try {
            byte[] bytes = JpegEncoder.encode(pixels, w, h, quality);
            for (int i = 0; bytes.length > maxBytes && i < LOWER_QUALITIES.length; i++) {
               if (LOWER_QUALITIES[i] < quality) {
                  bytes = JpegEncoder.encode(pixels, w, h, LOWER_QUALITIES[i]);
               }
            }
            return bytes.length <= maxBytes ? new Picture(bytes, "image/jpeg", w, h) : null;
         } catch (LinkageError | InternalError e) {
            // The image classes cannot be loaded in this Java runtime: use PNG from now on.
            jpegMissing = true;
         } catch (Exception e) {
            // No JPEG writer, or it failed on this picture: use PNG.
         }
      }
      byte[] bytes = png(pixels, w, h);
      return bytes.length <= maxBytes ? new Picture(bytes, "image/png", w, h) : null;
   }

   /** Scales a picture down by averaging the source pixels under each new pixel. */
   static int[] scale(int[] rgb, int width, int height, int newWidth, int newHeight) {
      int[] out = new int[newWidth * newHeight];
      for (int y = 0; y < newHeight; y++) {
         int y0 = (int)((long)y * height / newHeight);
         int y1 = Math.max(y0 + 1, (int)((long)(y + 1) * height / newHeight));
         for (int x = 0; x < newWidth; x++) {
            int x0 = (int)((long)x * width / newWidth);
            int x1 = Math.max(x0 + 1, (int)((long)(x + 1) * width / newWidth));
            long red = 0L;
            long green = 0L;
            long blue = 0L;
            for (int sy = y0; sy < y1; sy++) {
               int row = sy * width;
               for (int sx = x0; sx < x1; sx++) {
                  int p = rgb[row + sx];
                  red += p >> 16 & 0xFF;
                  green += p >> 8 & 0xFF;
                  blue += p & 0xFF;
               }
            }
            long count = (long)(y1 - y0) * (x1 - x0);
            out[y * newWidth + x] = (int)(red / count) << 16 | (int)(green / count) << 8 | (int)(blue / count);
         }
      }
      return out;
   }

   /** A PNG (8-bit RGB, no filtering) made with the JDK's deflater alone. */
   static byte[] png(int[] rgb, int width, int height) {
      byte[] raw = new byte[(width * 3 + 1) * height];
      int at = 0;
      for (int y = 0; y < height; y++) {
         raw[at++] = 0;
         for (int x = 0; x < width; x++) {
            int p = rgb[y * width + x];
            raw[at++] = (byte)(p >> 16);
            raw[at++] = (byte)(p >> 8);
            raw[at++] = (byte)p;
         }
      }
      Deflater deflater = new Deflater(Deflater.BEST_SPEED);
      deflater.setInput(raw);
      deflater.finish();
      ByteArrayOutputStream packed = new ByteArrayOutputStream(raw.length / 4 + 64);
      byte[] chunk = new byte[65536];
      while (!deflater.finished()) {
         packed.write(chunk, 0, deflater.deflate(chunk));
      }
      deflater.end();

      ByteArrayOutputStream out = new ByteArrayOutputStream(packed.size() + 64);
      out.writeBytes(new byte[] {(byte)0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
      byte[] header = new byte[13];
      putInt(header, 0, width);
      putInt(header, 4, height);
      header[8] = 8;
      header[9] = 2;
      pngChunk(out, "IHDR", header);
      pngChunk(out, "IDAT", packed.toByteArray());
      pngChunk(out, "IEND", new byte[0]);
      return out.toByteArray();
   }

   private static void pngChunk(ByteArrayOutputStream out, String type, byte[] data) {
      byte[] length = new byte[4];
      putInt(length, 0, data.length);
      byte[] name = type.getBytes(StandardCharsets.US_ASCII);
      CRC32 crc = new CRC32();
      crc.update(name);
      crc.update(data);
      byte[] sum = new byte[4];
      putInt(sum, 0, (int)crc.getValue());
      out.writeBytes(length);
      out.writeBytes(name);
      out.writeBytes(data);
      out.writeBytes(sum);
   }

   private static void putInt(byte[] target, int at, int value) {
      target[at] = (byte)(value >>> 24);
      target[at + 1] = (byte)(value >>> 16);
      target[at + 2] = (byte)(value >>> 8);
      target[at + 3] = (byte)value;
   }
}
