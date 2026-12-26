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

package org.watto.ge.plugin.archive;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.watto.Settings;
import org.watto.component.WSPluginException;
import org.watto.datatype.FileType;
import org.watto.datatype.Resource;
import org.watto.ge.helper.FieldValidator;
import org.watto.ge.plugin.ArchivePlugin;
import org.watto.io.FileManipulator;
import org.watto.io.converter.StringConverter;
import org.watto.task.TaskProgressManager;

/**
**********************************************************************************************

**********************************************************************************************
**/
public class Plugin_SHOP extends ArchivePlugin {

  private static final int ARCHIVE_VERSION = 0x00010000;
  private static final int CONTAINER_VERSION_5 = 0x00050000;
  private static final int MAGIC_MOVE = 0x4D4F5645; // "EVOM" on disc
  private static final int HEADER_SIZE = 1024;
  private static final int MAX_FREE_EXTENTS = 64;
  private static final int TABLE_CAPACITY_MULTIPLE = 128;
  private static final int BLOCK_ALIGNMENT = 64;

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  public Plugin_SHOP() {

    super("SHOP", "SHOP");

    //         read write replace rename
    setProperties(true, false, false, false);

    setGames("My Disney Kitchen");
    setExtensions("shop", "boot", "stag", "trak", "move"); // MUST BE LOWER CASE
    setPlatforms("PC");

    // MUST BE LOWER CASE !!!
    setFileTypes(new FileType("spri", "Sprite Image", FileType.TYPE_IMAGE),
        new FileType("step", "STEP Image", FileType.TYPE_IMAGE),
        new FileType("soun", "SOUN Audio", FileType.TYPE_AUDIO));

    //setTextPreviewExtensions("colours", "rat", "screen", "styles"); // LOWER CASE

    //setCanScanForFileTypes(true);

  }

  /**
  **********************************************************************************************
  Checks whether a 4-byte container type tag consists of printable ASCII FourCC characters.
  **********************************************************************************************
  **/
  private static boolean isAsciiFourCC(byte[] bytes) {
    if (bytes == null || bytes.length != 4) {
      return false;
    }
    for (int i = 0; i < 4; i++) {
      int c = bytes[i] & 0xFF;
      boolean valid = (c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '_'
          || c == '-';
      if (!valid) {
        return false;
      }
    }
    return true;
  }

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  @Override
  public int getMatchRating(FileManipulator fm) {
    try {

      int rating = 0;

      if (FieldValidator.checkExtension(fm, extensions)) {
        rating += 25;
      }

      long arcSize = fm.getLength();
      if (arcSize < HEADER_SIZE || (arcSize % BLOCK_ALIGNMENT) != 0) {
        return 0;
      }

      // 4 - Archive Version (0x00010000)
      if (fm.readInt() == ARCHIVE_VERSION) {
        rating += 5;
      }
      else {
        return 0;
      }

      // 4 - Archive Size
      if (FieldValidator.checkEquals(fm.readInt(), arcSize)) {
        rating += 5;
      }

      // 4 - Free Space Bytes
      int freeSpaceBytes = fm.readInt();
      if (freeSpaceBytes < 0 || freeSpaceBytes > arcSize || (freeSpaceBytes % BLOCK_ALIGNMENT) != 0) {
        return 0;
      }

      // 4 - Free Extent Count (0..64)
      int freeExtentCount = fm.readInt();
      if (freeExtentCount < 0 || freeExtentCount > MAX_FREE_EXTENTS) {
        return 0;
      }

      // 4 - Slot Table Capacity (positive multiple of 128)
      int tableCapacity = fm.readInt();
      if (tableCapacity <= 0 || (tableCapacity % TABLE_CAPACITY_MULTIPLE) != 0) {
        return 0;
      }

      long dataStart = HEADER_SIZE + (long) tableCapacity * 4L;
      if (dataStart > arcSize || (long) freeSpaceBytes > arcSize - dataStart) {
        return 0;
      }

      // 4 - Slot Count (0..tableCapacity)
      int slotCount = fm.readInt();
      if (slotCount < 0 || slotCount > tableCapacity) {
        return 0;
      }
      if (slotCount == 0 || Settings.getInt("MaxNumberOfFiles4") <= 0 || FieldValidator.checkNumFiles(slotCount)) {
        rating += 5;
      }

      // 4 - Free Slot Count (0..slotCount)
      int freeSlotCount = fm.readInt();
      if (freeSlotCount < 0 || freeSlotCount > slotCount) {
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
   * Reads an [archive] File into the Resources
   **********************************************************************************************
   **/
  @Override
  public Resource[] read(File path) {
    FileManipulator fm = null;
    try {

      // NOTE - Compressed files MUST know their DECOMPRESSED LENGTH
      //      - Uncompressed files MUST know their LENGTH

      addFileTypes();

      // RESETTING GLOBAL VARIABLES

      fm = new FileManipulator(path, false);

      long arcSize = fm.getLength();
      if (arcSize < HEADER_SIZE || (arcSize % BLOCK_ALIGNMENT) != 0) {
        throw new WSPluginException("Invalid SHOP archive size: " + arcSize);
      }

      // 4 - Archive Version (0x00010000)
      int version = fm.readInt();
      if (version != ARCHIVE_VERSION) {
        throw new WSPluginException("Invalid SHOP archive version: 0x" + Integer.toHexString(version));
      }

      // 4 - Archive Size (must match file length on disc and be 64-byte aligned)
      int headerFileSize = fm.readInt();
      FieldValidator.checkEquals(headerFileSize, arcSize);

      // 4 - Free Space Bytes
      int freeSpaceBytes = fm.readInt();
      if (freeSpaceBytes < 0 || (long) freeSpaceBytes > arcSize || (freeSpaceBytes % BLOCK_ALIGNMENT) != 0) {
        throw new WSPluginException("Invalid SHOP free space size: " + freeSpaceBytes);
      }

      // 4 - Free Extent Count (0..64)
      int freeExtentCount = fm.readInt();
      if (freeExtentCount < 0 || freeExtentCount > MAX_FREE_EXTENTS) {
        throw new WSPluginException("Invalid SHOP free extent count: " + freeExtentCount);
      }

      // 4 - Slot Table Capacity (positive multiple of 128)
      int tableCapacity = fm.readInt();
      if (tableCapacity <= 0 || (tableCapacity % TABLE_CAPACITY_MULTIPLE) != 0) {
        throw new WSPluginException("Invalid SHOP table capacity: " + tableCapacity);
      }

      long dataStart = HEADER_SIZE + (long) tableCapacity * 4L;
      if (dataStart > arcSize) {
        throw new WSPluginException("SHOP slot table extends past end of file: " + dataStart + " > " + arcSize);
      }
      if ((long) freeSpaceBytes > arcSize - dataStart) {
        throw new WSPluginException("Invalid SHOP free space size: " + freeSpaceBytes);
      }

      // 4 - Slot Count (high-water mark of allocated slot IDs: 0..tableCapacity)
      int slotCount = fm.readInt();
      if (slotCount < 0 || slotCount > tableCapacity) {
        throw new WSPluginException("Invalid SHOP slot count: " + slotCount);
      }
      if (slotCount > 0 && Settings.getInt("MaxNumberOfFiles4") > 0) {
        FieldValidator.checkNumFiles(slotCount);
      }

      // 4 - Free Slot Count (0..slotCount)
      int freeSlotCount = fm.readInt();
      if (freeSlotCount < 0 || freeSlotCount > slotCount) {
        throw new WSPluginException("Invalid SHOP free slot count: " + freeSlotCount);
      }

      // 4 - Free Slot Head (valid only when freeSlotCount > 0)
      int freeSlotHead = fm.readInt();

      // 4 - Archive Type FourCC (POHS, GATS, KART, TOOB, EVOM)
      boolean movie = fm.readInt() == MAGIC_MOVE;
      long modified = path.lastModified();
      List<Resource> frames = new ArrayList<>();

      // 4 - Creator Tag FourCC (DP5D, PF5D, TS5D, TR5D, EM5D)
      // 472 - Reserved
      // 512 - Free-Space Extent Table (only first freeExtentCount entries are valid; tail may be stale)
      fm.seek(HEADER_SIZE);

      TaskProgressManager.setMaximum(slotCount);

      // Read Slot Position Table for allocated slot IDs (0..slotCount-1)
      int[] posTable = new int[slotCount];
      for (int i = 0; i < slotCount; i++) {
        posTable[i] = fm.readInt();
        TaskProgressManager.setValue(i);
      }

      // Traverse the singly-linked free-slot list for EXACTLY freeSlotCount iterations
      boolean[] freedSlots = new boolean[slotCount];
      int cur = freeSlotHead;
      for (int i = 0; i < freeSlotCount; i++) {
        if (cur < 0 || cur >= slotCount || freedSlots[cur]) {
          throw new WSPluginException("Corrupt SHOP free-slot list at step " + i + " (slot " + cur + ")");
        }
        freedSlots[cur] = true;
        cur = posTable[cur];
      }

      Resource[] resources = new Resource[slotCount];
      int realNumFiles = 0;

      fm.getBuffer().setBufferSize(32); // small quick reads

      for (int slotId = 0; slotId < slotCount; slotId++) {
        if (freedSlots[slotId]) {
          TaskProgressManager.setValue(slotId);
          continue;
        }

        long pos = posTable[slotId];
        if (pos == 0) {
          // Empty slot (defensive guard)
          TaskProgressManager.setValue(slotId);
          continue;
        }

        if (pos < dataStart || pos + 8L > arcSize || (pos % BLOCK_ALIGNMENT) != 0) {
          throw new WSPluginException("Invalid SHOP container offset for slot " + slotId + ": " + pos);
        }

        fm.seek(pos);

        // 4 - Record ID (must equal slotId)
        int recordId = fm.readInt();
        if (recordId != slotId) {
          throw new WSPluginException("SHOP container record ID mismatch: expected " + slotId + ", got " + recordId);
        }

        // 4 - Payload Length
        int length = fm.readInt();
        FieldValidator.checkLength(length, arcSize);

        // Verify 64-byte-aligned record fits within the archive without integer overflow
        long alignedSize = (((long) length + 71L) / BLOCK_ALIGNMENT) * BLOCK_ALIGNMENT;
        if (pos + alignedSize > arcSize) {
          throw new WSPluginException("SHOP container extends past end of archive for slot " + slotId);
        }

        long payloadOffset = pos + 8L;
        String filename = Resource.generateFilename(slotId);
        boolean movieFrame = false;

        if (length >= 8) {
          // 4 - Container Version (0x00050000 for typed v5 containers)
          int containerVersion = fm.readInt();

          // 4 - File Type (FourCC stored reversed on disc)
          byte[] typeBytes = fm.readBytes(4);

          if (containerVersion == CONTAINER_VERSION_5 && isAsciiFourCC(typeBytes)) {
            String type = StringConverter.reverse(new String(typeBytes, StandardCharsets.US_ASCII));
            filename += "." + type;
            movieFrame = movie && type.equals("STEP");
          }
          else if (typeBytes[0] == 0 && typeBytes[1] == 0 && typeBytes[2] == 0 && typeBytes[3] == 0) {
            filename += ".TEXT";
          }
        }

        if (movieFrame) {
          // Preserve slot order even when GE sorts or filters the returned resources.
          // A new keyframe starts an independent sequence. Leave malformed frames
          // in the sequence so the viewer cannot silently skip a broken delta.
          if (length >= 0x26) {
            fm.seek(payloadOffset + 0x24);
            if (fm.readShort() == 1) {
              frames = new ArrayList<>();
            }
          }
          Resource frame = new ShopMovieFrame(path, filename, payloadOffset, length, frames, arcSize, modified);
          frames.add(frame);
          resources[realNumFiles++] = frame;
        }
        else {
          resources[realNumFiles++] = new Resource(path, filename, payloadOffset, length);
        }

        TaskProgressManager.setValue(slotId);
      }

      resources = resizeResources(resources, realNumFiles);

      fm.close();
      fm = null;

      return resources;

    }
    catch (Throwable t) {
      logError(t);
      return null;
    }
    finally {
      if (fm != null) {
        try {
          fm.close();
        }
        catch (Throwable ignored) {
        }
      }
    }
  }

  /** The STEP sequence containing this resource, scoped to one read of an unchanged MOVE archive. */
  public static List<Resource> getMovieFrames(Resource resource) {
    if (!(resource instanceof ShopMovieFrame)) {
      return null;
    }
    ShopMovieFrame frame = (ShopMovieFrame) resource;
    File source = frame.getSource();
    if (source.length() != frame.archiveSize || source.lastModified() != frame.archiveModified) {
      return null;
    }
    return Collections.unmodifiableList(frame.frames);
  }

  /**
  **********************************************************************************************
  If an archive doesn't have filenames stored in it, the scanner can come here to try to work out
  what kind of file a Resource is. This method allows the plugin to provide additional plugin-specific
  extensions, which will be tried before any standard extensions.
  @return null if no extension can be determined, or the extension if one can be found
  **********************************************************************************************
  **/
  @Override
  public String guessFileExtension(Resource resource, byte[] headerBytes, int headerInt1, int headerInt2, int headerInt3, short headerShort1, short headerShort2, short headerShort3, short headerShort4, short headerShort5, short headerShort6) {

    /*
    if (headerInt1 == 2037149520) {
      return "js";
    }
    */

    return null;
  }

}

/** Keep frame order with the resources, independent of GE's currently selected archive. */
final class ShopMovieFrame extends Resource {
  final List<Resource> frames;
  final long archiveSize;
  final long archiveModified;

  ShopMovieFrame(File path, String name, long offset, long length, List<Resource> frames, long archiveSize, long archiveModified) {
    super(path, name, offset, length);
    this.frames = frames;
    this.archiveSize = archiveSize;
    this.archiveModified = archiveModified;
  }
}
