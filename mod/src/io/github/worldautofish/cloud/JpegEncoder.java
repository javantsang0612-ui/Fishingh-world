package io.github.worldautofish.cloud;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * The only class of this package that uses {@code javax.imageio} (and the image classes it needs).
 * {@link ScreenshotEncoder} calls it inside a guard and falls back to PNG when the Java runtime
 * has no JPEG writer or cannot load these classes. Call it on a worker thread, never the game thread.
 */
final class JpegEncoder {
   private JpegEncoder() {
   }

   /** JPEG bytes of a picture given as one 0xRRGGBB int per pixel, row by row. Quality is 0 to 1. */
   static byte[] encode(int[] rgb, int width, int height, float quality) throws IOException {
      BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
      image.setRGB(0, 0, width, height, rgb, 0, width);
      Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
      if (!writers.hasNext()) {
         throw new IOException("this Java runtime has no JPEG writer");
      }
      ImageWriter writer = writers.next();
      ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.max(4096, width * height / 6));
      try (MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
         ImageWriteParam param = writer.getDefaultWriteParam();
         param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
         param.setCompressionQuality(Math.max(0.05F, Math.min(1.0F, quality)));
         writer.setOutput(out);
         writer.write(null, new IIOImage(image, null, null), param);
         out.flush();
      } finally {
         writer.dispose();
      }
      return bytes.toByteArray();
   }
}
