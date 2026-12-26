/*
 * Application:  Game Extractor
 * Author:       wattostudios
 * Website:      http://www.watto.org
 * Copyright:    Copyright (c) 2002-2025 wattostudios
 *
 * License Information:
 * This program is free software; you can redistribute it and/or modify it under the terms of the GNU General Public License
 * published by the Free Software Foundation; either version 2 of the License, or (at your option) any later versions. This
 * program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranties
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License at http://www.gnu.org for more
 * details. For further information on this application, refer to the authors' website.
 */

package org.watto.ge.plugin.viewer;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.watto.SingletonManager;
import org.watto.component.PreviewPanel;
import org.watto.component.PreviewPanel_Image;
import org.watto.datatype.Archive;
import org.watto.datatype.ImageResource;
import org.watto.datatype.Resource;
import org.watto.ge.helper.FieldValidator;
import org.watto.ge.plugin.AllFilesPlugin;
import org.watto.ge.plugin.ArchivePlugin;
import org.watto.ge.plugin.ViewerPlugin;
import org.watto.ge.plugin.archive.Plugin_SHOP;
import org.watto.io.FileManipulator;
import org.watto.io.buffer.ExporterByteBuffer;
import org.watto.io.buffer.FileBuffer;
import org.watto.io.converter.IntConverter;

/**
**********************************************************************************************
Viewer plugin for DreamFactory 5.0 STEP ("PETS") 8-bit indexed compressed images.
**********************************************************************************************
**/
public class Viewer_SHOP_STEP_PETS extends ViewerPlugin {

  private static final int CONTAINER_VERSION_5 = 0x00050000;
  private static final int MAGIC_STEP = 0x53544550; // "PETS" on disc
  private static final int HEADER_SIZE = 0x428; // 1064 bytes (40-byte header + 1024-byte palette)
  private static final int PALETTE_BYTES = 1024;
  private static final long MAX_PIXELS = 16L * 1024L * 1024L;
  private static final long MAX_STREAM_BYTES = 64L * 1024L * 1024L;

  // Keep one recent indexed frame for sequential reads and sparse checkpoints for seeks.
  // The identity of the first Resource changes on every archive read and at each keyframe.
  private static final int CHECKPOINT_BYTES = 16 * 1024 * 1024;
  private final TreeMap<Integer, byte[]> checkpoints = new TreeMap<>();
  private WeakReference<Resource> cachedKey = new WeakReference<>(null);
  private int cachedWidth, cachedHeight;
  private int lastIndex = -1;
  private byte[] lastCanvas;

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  public Viewer_SHOP_STEP_PETS() {
    super("SHOP_STEP_PETS", "SHOP_STEP_PETS Image");
    setExtensions("step");

    setGames("My Disney Kitchen");
    setPlatforms("PC");
    setStandardFileFormat(false);
  }

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  @Override
  public boolean canWrite(PreviewPanel panel) {
    return false;
  }

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  @Override
  public boolean canReplace(PreviewPanel panel) {
    return false;
  }

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  @Override
  public int getMatchRating(FileManipulator fm) {
    try {

      int rating = 0;

      ArchivePlugin plugin = Archive.getReadPlugin();
      if (plugin instanceof Plugin_SHOP) {
        rating += 50;
      }
      else if (!(plugin instanceof AllFilesPlugin)) {
        return 0;
      }

      if (FieldValidator.checkExtension(fm, extensions)) {
        rating += 25;
      }
      else {
        return 0;
      }

      long remaining = fm.getRemainingLength();
      if (remaining < HEADER_SIZE) {
        return 0;
      }

      // 4 - Container Version (0x00050000 LE)
      if (fm.readInt() == CONTAINER_VERSION_5) {
        rating += 5;
      }
      else {
        return 0;
      }

      // 4 - Header ("PETS")
      String header = fm.readString(4);
      if (header.equals("PETS")) {
        rating += 50;
      }
      else {
        return 0;
      }

      // 16 - Reserved
      fm.skip(16);

      // 4 - Stream End Offset
      long streamEndOffset = IntConverter.unsign(fm.readInt());
      if (streamEndOffset < HEADER_SIZE || streamEndOffset > remaining) {
        return 0;
      }

      // 4 - Reserved
      fm.skip(4);

      // 2 - Image Height (note: height precedes width)
      short height = fm.readShort();
      // 2 - Image Width (positive and even)
      short width = fm.readShort();
      int flag = fm.readShort();
      if (height <= 0 || width <= 0 || (width & 1) != 0 || (flag != 0 && flag != 1)) {
        return 0;
      }

      return rating;

    }
    catch (Throwable t) {
      return 0;
    }
  }

  /**
  **********************************************************************************************
  Reads a resource from the FileManipulator, and generates a PreviewPanel for it. The FileManipulator
  is an extracted temp file, not the original archive!
  **********************************************************************************************
  **/
  @Override
  public PreviewPanel read(FileManipulator fm) {
    try {

      ImageResource imageResource = readThumbnail(fm);

      if (imageResource == null) {
        return null;
      }

      PreviewPanel_Image preview = new PreviewPanel_Image(imageResource);

      return preview;

    }
    catch (Throwable t) {
      logError(t);
      return null;
    }
  }

  /**
  **********************************************************************************************
  Reads a resource from the FileManipulator, and generates a Thumbnail for it. The FileManipulator
  is an extracted temp file, not the original archive!
  **********************************************************************************************
  **/
  @Override
  public ImageResource readThumbnail(FileManipulator fm) {
    try {

      long remaining = fm.getRemainingLength();
      if (remaining < HEADER_SIZE) {
        return null;
      }

      ByteBuffer header = ByteBuffer.wrap(fm.readBytes(40)).order(ByteOrder.LITTLE_ENDIAN);
      int height = header.getShort(0x20);
      int width = header.getShort(0x22);
      int flag = header.getShort(0x24);
      int stride = (width + 3) & ~3;
      if (height <= 0 || width <= 0 || (width & 1) != 0 || (long) stride * height > MAX_PIXELS
          || (flag != 0 && flag != 1)) {
        return null;
      }
      int streamLen = streamLength(header, remaining, width, height, flag);
      if (streamLen < 0) {
        return null;
      }

      // 1024 - 256-entry BGRA palette (STEP images are 100% opaque; byte 3 is ignored)
      byte[] paletteBytes = fm.readBytes(PALETTE_BYTES);
      int[] palette = new int[256];
      for (int i = 0; i < 256; i++) {
        int off = i * 4;
        int b = paletteBytes[off] & 0xFF;
        int g = paletteBytes[off + 1] & 0xFF;
        int r = paletteBytes[off + 2] & 0xFF;
        palette[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
      }

      // Compressed pixel stream [0x428 .. streamEndOffset)
      byte[] stream = fm.readBytes(streamLen);

      byte[] buf;
      if (flag == 1) {
        buf = new byte[stride * height];
        if (!decodeIndices(stream, streamLen, width, height, stride, buf)) {
          return null;
        }
      }
      else {
        buf = readMovieFrame(fm, header, paletteBytes, stream, width, height, stride);
        if (buf == null) {
          return null; // A detached delta has no reliable starting canvas.
        }
      }

      // Apply only the requested frame's palette, including to retained indices.
      int[] pixels = new int[width * height];
      int outPos = 0;
      int inRow = 0;
      for (int y = 0; y < height; y++, inRow += stride) {
        for (int x = 0; x < width; x++) {
          pixels[outPos++] = palette[buf[inRow + x] & 0xFF];
        }
      }

      ImageResource imageResource = new ImageResource(pixels, width, height);

      fm.close();

      return imageResource;

    }
    catch (Throwable t) {
      logError(t);
      return null;
    }
  }

  /** Validate every replayed frame against the requested geometry and its own payload bounds. */
  private static int streamLength(ByteBuffer header, long length, int width, int height, int flag) {
    long end = IntConverter.unsign(header.getInt(0x18));
    if (header.getInt(0) != CONTAINER_VERSION_5 || header.getInt(4) != MAGIC_STEP
        || header.getShort(0x20) != height || header.getShort(0x22) != width || header.getShort(0x24) != flag
        || end > length || end - HEADER_SIZE < height || end - HEADER_SIZE > MAX_STREAM_BYTES) {
      return -1;
    }
    return (int) (end - HEADER_SIZE);
  }

  /** GE supplies the resource separately from the thumbnail buffer or extracted preview file. */
  private static Resource currentFrame(FileManipulator fm) {
    Object current = SingletonManager.get("CurrentResource");
    if (!(current instanceof Resource)) {
      return null;
    }
    Resource frame = (Resource) current;
    File file = fm.getFile();
    if (fm.getBuffer() instanceof FileBuffer) {
      if (!file.equals(frame.getExportedPath())) {
        return null;
      }
    }
    else if (!(fm.getBuffer() instanceof ExporterByteBuffer) || (file != null && !file.equals(new File(frame.getName())))) {
      return null;
    }
    File archive = Archive.getBasePath();
    Resource[] active = Archive.getResources();
    if ((archive != null && !archive.equals(frame.getSource())) || frame.getLength() != fm.getLength()
        || (active.length > 0 && !Arrays.asList(active).contains(frame))) {
      return null;
    }
    return frame;
  }

  private static boolean matches(RandomAccessFile file, byte[] expected) throws IOException {
    byte[] block = new byte[Math.min(expected.length, 8192)];
    for (int offset = 0; offset < expected.length; offset += block.length) {
      int length = Math.min(expected.length - offset, block.length);
      file.readFully(block, 0, length);
      for (int i = 0; i < length; i++) {
        if (block[i] != expected[offset + i]) {
          return false;
        }
      }
    }
    return true;
  }

  /** Replay in slot order without using GE's shared exporter while it is serving this thumbnail. */
  private synchronized byte[] readMovieFrame(FileManipulator fm, ByteBuffer target, byte[] palette, byte[] stream,
      int width, int height, int stride) throws IOException {
    Resource frame = currentFrame(fm);
    List<Resource> frames = Plugin_SHOP.getMovieFrames(frame);
    if (frames == null) {
      return null;
    }
    int index = frames.indexOf(frame);
    if (index <= 0) {
      return null;
    }

    Resource key = frames.get(0);
    if (cachedKey.get() != key || cachedWidth != width || cachedHeight != height) {
      checkpoints.clear();
      lastIndex = -1;
      lastCanvas = null;
      cachedKey = new WeakReference<>(key);
      cachedWidth = width;
      cachedHeight = height;
    }

    int capacity = Math.min(64, CHECKPOINT_BYTES / (stride * height));
    int interval = 1 + (frames.size() - 1) / capacity;
    Map.Entry<Integer, byte[]> checkpoint = checkpoints.lowerEntry(index);
    int start = 0;
    byte[] canvas = null;
    if (checkpoint != null) {
      start = checkpoint.getKey() + 1;
      canvas = checkpoint.getValue();
    }
    if (lastIndex >= start && lastIndex < index) {
      start = lastIndex + 1;
      canvas = lastCanvas;
    }
    // Never mutate a cached canvas, even if a later delta turns out to be malformed.
    canvas = canvas == null ? new byte[stride * height] : canvas.clone();

    try (RandomAccessFile source = new RandomAccessFile(frame.getSource(), "r")) {
      ByteBuffer header = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
      for (int i = start; i <= index; i++) {
        Resource part = frames.get(i);
        if (part.getLength() < HEADER_SIZE) {
          return null;
        }
        source.seek(part.getOffset());
        source.readFully(header.array());
        int length = streamLength(header, part.getLength(), width, height, i == 0 ? 1 : 0);
        if (length < 0) {
          return null;
        }
        byte[] data;
        if (i == index) {
          // A stale CurrentResource must not seed an unrelated thumbnail or export.
          if (!header.equals(target) || !matches(source, palette) || !matches(source, stream)) {
            return null;
          }
          data = stream;
        }
        else {
          source.seek(part.getOffset() + HEADER_SIZE);
          data = new byte[length];
          source.readFully(data);
        }
        if (!decodeIndices(data, length, width, height, stride, canvas)) {
          return null;
        }
        if (i % interval == 0) {
          checkpoints.put(i, canvas.clone());
        }
      }
    }
    lastIndex = index;
    lastCanvas = canvas;
    return canvas;
  }

  /**
  **********************************************************************************************
  Decompresses a STEP pixel stream into the strided 8-bit indexed pixel buffer.
  Returns true on success (including exact stream end verification), false on any format error.
  **********************************************************************************************
  **/
  private static boolean decodeIndices(byte[] stream, int streamLen, int width, int height, int stride, byte[] buf) {
    int pos = 0;
    int rowDst = 0;

    for (int y = 0; y < height; y++, rowDst += stride) {
      if (pos >= streamLen) {
        return false;
      }

      int rowMode = stream[pos++] & 0xFF;

      if (rowMode == 0x04) {
        // Raw uncompressed row
        if (streamLen - pos < width) {
          return false;
        }
        System.arraycopy(stream, pos, buf, rowDst, width);
        pos += width;
      }
      else if (rowMode == 0x28) {
        // Skip row: retain existing canvas bytes
      }
      else if (rowMode >= 0x2C && rowMode <= 0x48 && (rowMode & 0x03) == 0) {
        // Full row copy from reference row y + dy
        int dy = rowModeToDeltaY((rowMode - 0x2C) >>> 2);
        int refY = y + dy;
        if (refY < 0 || refY >= height) {
          return false;
        }
        System.arraycopy(buf, refY * stride, buf, rowDst, width);
      }
      else if (rowMode >= 0x08 && rowMode <= 0x24 && (rowMode & 0x03) == 0) {
        // Run-encoded row with reference row y + dy (bounds-checked only when Mode 1 or Mode 3 runs)
        int dy = rowModeToDeltaY((rowMode - 0x08) >>> 2);
        int refY = y + dy;
        int dst = rowDst;
        int ref = rowDst + dy * stride;
        int rem = width;

        while (rem > 0) {
          if (pos >= streamLen) {
            return false;
          }

          int cmd = stream[pos++] & 0xFF;
          int mode = cmd & 0x07;
          int count = cmd >>> 3;
          if (count == 0) {
            if (pos >= streamLen) {
              return false;
            }
            count = (stream[pos++] & 0xFF) + 32;
          }

          if (count < 1 || count > rem) {
            return false;
          }

          switch (mode) {
            case 0: {
              // Horizontal-predictor bitstream delta run
              if (count < 2 || pos >= streamLen) {
                return false;
              }
              buf[dst] = stream[pos++];
              pos = decodeDeltaRun(stream, pos, streamLen, buf, dst + 1, dst, count - 1);
              if (pos < 0) {
                return false;
              }
              break;
            }
            case 1: {
              // Reference-row-predictor bitstream delta run
              if (refY < 0 || refY >= height) {
                return false;
              }
              pos = decodeDeltaRun(stream, pos, streamLen, buf, dst, ref, count);
              if (pos < 0) {
                return false;
              }
              break;
            }
            case 2: {
              // Skip pixels: preserve existing canvas contents
              break;
            }
            case 3: {
              // Copy from reference row
              if (refY < 0 || refY >= height) {
                return false;
              }
              System.arraycopy(buf, ref, buf, dst, count);
              break;
            }
            case 4: {
              // Repeat immediately preceding pixel
              if (dst <= 0) {
                return false;
              }
              byte value = buf[dst - 1];
              Arrays.fill(buf, dst, dst + count, value);
              break;
            }
            case 5: {
              // Literal byte run
              if (streamLen - pos < count) {
                return false;
              }
              System.arraycopy(stream, pos, buf, dst, count);
              pos += count;
              break;
            }
            case 6: {
              // Solid color fill
              if (pos >= streamLen) {
                return false;
              }
              byte value = stream[pos++];
              Arrays.fill(buf, dst, dst + count, value);
              break;
            }
            case 7: {
              // LZ77 back-reference copy (with exact 1/2/4-byte chunked overlap semantics)
              if (streamLen - pos < 2) {
                return false;
              }
              int offset = (stream[pos] & 0xFF) | ((stream[pos + 1] & 0xFF) << 8);
              pos += 2;
              if (offset <= 0 || offset > dst) {
                return false;
              }
              int src = dst - offset;
              int d = dst;
              if ((count & 1) != 0) {
                buf[d++] = buf[src++];
              }
              if ((count & 2) != 0) {
                byte b0 = buf[src];
                byte b1 = buf[src + 1];
                buf[d] = b0;
                buf[d + 1] = b1;
                src += 2;
                d += 2;
              }
              int dwords = count >>> 2;
              for (int i = 0; i < dwords; i++) {
                byte b0 = buf[src];
                byte b1 = buf[src + 1];
                byte b2 = buf[src + 2];
                byte b3 = buf[src + 3];
                buf[d] = b0;
                buf[d + 1] = b1;
                buf[d + 2] = b2;
                buf[d + 3] = b3;
                src += 4;
                d += 4;
              }
              break;
            }
            default: {
              return false;
            }
          }

          dst += count;
          ref += count;
          rem -= count;
        }
      }
      else {
        // Invalid row mode
        return false;
      }
    }

    // Final stream cursor must land exactly on stream_end_offset
    return (pos == streamLen);
  }

  /**
  **********************************************************************************************
  Maps a 0..7 reference-row slot index to its signed row delta dy in {-4,-3,-2,-1,+1,+2,+3,+4}.
  **********************************************************************************************
  **/
  private static int rowModeToDeltaY(int index) {
    if (index < 4) {
      return index - 4; // 0->-4, 1->-3, 2->-2, 3->-1
    }
    return index - 3; // 4->+1, 5->+2, 6->+3, 7->+4
  }

  /**
  **********************************************************************************************
  Decodes an MSB-first unary-prefixed bitstream delta run (Run Modes 0 and 1).
  Returns the byte-aligned stream position after the run, or -1 if the stream is truncated.
  **********************************************************************************************
  **/
  private static int decodeDeltaRun(byte[] stream, int startPos, int streamLen, byte[] buf, int dstIdx, int predIdx, int count) {
    int bytePos = startPos;
    int bitMask = 0;
    int currentByte = 0;

    for (int i = 0; i < count; i++) {
      int z = 0;
      while (z < 8) {
        if (bitMask == 0) {
          if (bytePos >= streamLen) {
            return -1;
          }
          currentByte = stream[bytePos++] & 0xFF;
          bitMask = 0x80;
        }
        int bit = (currentByte & bitMask) != 0 ? 1 : 0;
        bitMask >>>= 1;
        if (bit != 0) {
          break;
        }
        z++;
      }

      int delta;
      if (z == 0) {
        delta = 0;
      }
      else if (z < 8) {
        if (bitMask == 0) {
          if (bytePos >= streamLen) {
            return -1;
          }
          currentByte = stream[bytePos++] & 0xFF;
          bitMask = 0x80;
        }
        int signBit = (currentByte & bitMask) != 0 ? 1 : 0;
        bitMask >>>= 1;
        delta = (signBit != 0) ? z : -z;
      }
      else {
        int d = 0;
        for (int b = 0; b < 8; b++) {
          if (bitMask == 0) {
            if (bytePos >= streamLen) {
              return -1;
            }
            currentByte = stream[bytePos++] & 0xFF;
            bitMask = 0x80;
          }
          d = (d << 1) | ((currentByte & bitMask) != 0 ? 1 : 0);
          bitMask >>>= 1;
        }
        delta = d;
      }

      int pred = buf[predIdx++] & 0xFF;
      buf[dstIdx++] = (byte) ((pred + delta) & 0xFF);
    }

    return bytePos;
  }

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  @Override
  public void write(PreviewPanel preview, FileManipulator fm) {
  }

}
