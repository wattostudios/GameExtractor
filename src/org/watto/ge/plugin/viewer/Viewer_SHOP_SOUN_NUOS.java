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

import java.io.ByteArrayInputStream;
import java.io.File;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.DataLine.Info;
import javax.sound.sampled.UnsupportedAudioFileException;

import org.watto.ErrorLogger;
import org.watto.component.PreviewPanel;
import org.watto.component.PreviewPanel_Audio;
import org.watto.datatype.Archive;
import org.watto.ge.helper.FieldValidator;
import org.watto.ge.plugin.AllFilesPlugin;
import org.watto.ge.plugin.ArchivePlugin;
import org.watto.ge.plugin.ViewerPlugin;
import org.watto.ge.plugin.archive.Plugin_SHOP;
import org.watto.io.FileManipulator;

/**
**********************************************************************************************
Viewer plugin for DreamFactory 5.0 SOUN ("NUOS") block-compressed mono PCM audio.
**********************************************************************************************
**/
public class Viewer_SHOP_SOUN_NUOS extends ViewerPlugin {

  private static final int CONTAINER_VERSION_5 = 0x00050000;
  private static final int MAGIC_SOUN = 0x534F554E; // "NUOS" on disc
  private static final int HEADER_SIZE = 0x2C; // 44 bytes
  private static final int WAV_HEADER_SIZE = 44;
  private static final long MAX_INPUT_BYTES = 128L * 1024L * 1024L;
  private static final long MAX_WAV_BYTES = 128L * 1024L * 1024L;

  /** IMA ADPCM step index adjustment table (16 entries). */
  private static final int[] IMA_INDEX_TABLE = {
      -1, -1, -1, -1, 2, 4, 6, 8,
      -1, -1, -1, -1, 2, 4, 6, 8
  };

  /** IMA ADPCM quantizer step size table (89 entries, indices 0..88). */
  private static final int[] IMA_STEP_TABLE = {
      7, 8, 9, 10, 11, 12, 13, 14,
      16, 17, 19, 21, 23, 25, 28, 31,
      34, 37, 41, 45, 50, 55, 60, 66,
      73, 80, 88, 97, 107, 118, 130, 143,
      157, 173, 190, 209, 230, 253, 279, 307,
      337, 371, 408, 449, 494, 544, 598, 658,
      724, 796, 876, 963, 1060, 1166, 1282, 1411,
      1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
      3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484,
      7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
      15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794,
      32767
  };

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  public Viewer_SHOP_SOUN_NUOS() {
    super("SHOP_SOUN_NUOS", "SHOP_SOUN_NUOS Audio");
    setExtensions("soun");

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

      // 4 - Header ("NUOS")
      String header = fm.readString(4);
      if (header.equals("NUOS")) {
        rating += 50;
      }
      else {
        return 0;
      }

      // 16 - Reserved
      // 2 - Compression Type
      // 2 - Sample Bytes
      fm.skip(20);

      // 4 - Sample Rate (11025, 22050, or 44100)
      int sampleRate = fm.readInt();
      if (sampleRate == 11025 || sampleRate == 22050 || sampleRate == 44100) {
        rating += 5;
      }
      else {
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
  Decodes a complete SOUN ("NUOS") payload into a standard 44-byte-header WAV file containing
  native-sample-rate 16-bit signed little-endian mono PCM audio.
  Returns null for unsupported sample rates, invalid block bounds or undecodable audio.
  The redundant native byte counts at 0x20 and 0x24 are advisory for preview. Derive sample
  counts from the rate and block count, and bound reads by the offset table. In particular,
  an 8-bit source block expands to twice its native byte count in the 16-bit WAV output.
  **********************************************************************************************
  **/
  public static byte[] decodeToWav(byte[] data) {
    if (data == null || data.length < HEADER_SIZE) {
      return null;
    }

    // 0x00: Container version (0x00050000 LE)
    int version = readS32LE(data, 0x00);
    if (version != CONTAINER_VERSION_5) {
      return null;
    }

    // 0x04: Magic (0x534F554E LE = "NUOS")
    int magic = readS32LE(data, 0x04);
    if (magic != MAGIC_SOUN) {
      return null;
    }

    // 0x18: Compression type, 0x1A: Sample bytes
    int compressionType = readU16LE(data, 0x18);
    int sampleBytes = readU16LE(data, 0x1A);

    // 0x1C: Native sample rate
    long sampleRateLong = readU32LE(data, 0x1C);
    int nativeSamplesPerBlock;
    if (sampleRateLong == 11025L) {
      nativeSamplesPerBlock = 512;
    }
    else if (sampleRateLong == 22050L) {
      nativeSamplesPerBlock = 1024;
    }
    else if (sampleRateLong == 44100L) {
      nativeSamplesPerBlock = 2048;
    }
    else {
      return null;
    }
    int sampleRate = (int) sampleRateLong;

    // 0x28: Block count (block offset table has block_count + 1 entries)
    long blockCountLong = readU32LE(data, 0x28);
    long tableEndLong = (long) HEADER_SIZE + (blockCountLong + 1L) * 4L;
    if (tableEndLong > data.length) {
      return null;
    }

    int blockCount = (int) blockCountLong;
    int tableEnd = (int) tableEndLong;

    // Read and validate all block_count + 1 block offsets before allocating output
    int[] blockOffsets = new int[blockCount + 1];
    long prevOffset = -1L;
    for (int i = 0; i <= blockCount; i++) {
      long off = readU32LE(data, HEADER_SIZE + i * 4);
      if (off < tableEnd || off > data.length) {
        return null;
      }
      if (prevOffset > off) {
        return null;
      }
      prevOffset = off;
      blockOffsets[i] = (int) off;
    }

    // Determine codec and minimum valid compressed block size
    int codec;
    int minBlockBytes;
    if (sampleBytes == 1) {
      codec = 1;
      // 1 initial byte + at least ceil((N - 1) / 64) 1-byte RLE repeat commands
      minBlockBytes = 1 + ((nativeSamplesPerBlock - 1 + 63) / 64);
    }
    else if (compressionType != 0) {
      codec = 2;
      // 3-byte IMA header + N / 2 packed nibble bytes
      minBlockBytes = 3 + (nativeSamplesPerBlock >>> 1);
    }
    else {
      codec = 3;
      // 1 byte per native sample
      minBlockBytes = nativeSamplesPerBlock;
    }

    for (int i = 0; i < blockCount; i++) {
      int blockLen = blockOffsets[i + 1] - blockOffsets[i];
      if (blockLen < minBlockBytes) {
        return null;
      }
    }

    // Guard output PCM / WAV size against integer overflow and unbounded allocations
    long totalSamples = (long) blockCount * (long) nativeSamplesPerBlock;
    long pcmBytesLong = totalSamples * 2L;
    long totalWavBytesLong = (long) WAV_HEADER_SIZE + pcmBytesLong;
    if (pcmBytesLong < 0L || totalWavBytesLong > MAX_WAV_BYTES) {
      return null;
    }

    int pcmBytes = (int) pcmBytesLong;
    byte[] wav = new byte[(int) totalWavBytesLong];

    // Write standard 44-byte RIFF/WAVE header (PCM 0x0001, mono, 16-bit LE, native sampleRate)
    writeWavHeader(wav, sampleRate, pcmBytes);

    // Decode each independent block into its native-rate 16-bit PCM slice
    int outPos = WAV_HEADER_SIZE;
    int blockPcmBytes = nativeSamplesPerBlock * 2;
    for (int i = 0; i < blockCount; i++) {
      int blockStart = blockOffsets[i];
      int blockEnd = blockOffsets[i + 1];

      boolean ok;
      if (codec == 1) {
        ok = decodeCodec1Block(data, blockStart, blockEnd, nativeSamplesPerBlock, wav, outPos);
      }
      else if (codec == 2) {
        ok = decodeCodec2Block(data, blockStart, blockEnd, nativeSamplesPerBlock, wav, outPos);
      }
      else {
        ok = decodeCodec3Block(data, blockStart, blockEnd, nativeSamplesPerBlock, wav, outPos);
      }

      if (!ok) {
        return null;
      }

      outPos += blockPcmBytes;
    }

    return wav;
  }

  /**
  **********************************************************************************************
  Codec 1: 7-bit RLE + Packed 4-bit Nibble-Delta PCM (sample_bytes == 1).
  **********************************************************************************************
  **/
  private static boolean decodeCodec1Block(byte[] data, int blockStart, int blockEnd, int n, byte[] wav, int outPos) {
    int p = blockStart;
    if (p >= blockEnd) {
      return false;
    }

    // 1. Initial sample
    int acc = data[p++] & 0xFF;
    short sample = codec1ToPcm16(acc);
    wav[outPos++] = (byte) (sample & 0xFF);
    wav[outPos++] = (byte) ((sample >>> 8) & 0xFF);
    int samplesEmitted = 1;

    // 2. Command loop
    while (samplesEmitted < n) {
      if (p >= blockEnd) {
        return false;
      }

      int cmd = data[p++] & 0xFF;
      if ((cmd & 0x80) == 0) {
        // Case A: Absolute 7-bit sample (0x00..0x7F)
        acc = cmd;
        sample = codec1ToPcm16(acc);
        wav[outPos++] = (byte) (sample & 0xFF);
        wav[outPos++] = (byte) ((sample >>> 8) & 0xFF);
        samplesEmitted++;
      }
      else if ((cmd & 0xC0) == 0xC0) {
        // Case B: RLE Repeat (0xC0..0xFF), count = 1..64
        int count = (cmd & 0x3F) + 1;
        if (samplesEmitted + count > n) {
          return false;
        }
        sample = codec1ToPcm16(acc);
        byte lo = (byte) (sample & 0xFF);
        byte hi = (byte) ((sample >>> 8) & 0xFF);
        for (int k = 0; k < count; k++) {
          wav[outPos++] = lo;
          wav[outPos++] = hi;
        }
        samplesEmitted += count;
      }
      else {
        // Case C: Packed 4-bit Nibble-Delta Run (0x80..0xBF), pair_count = 1..64 bytes
        int pairCount = (cmd & 0x3F) + 1;
        if (samplesEmitted + pairCount * 2 > n) {
          return false;
        }
        if (blockEnd - p < pairCount) {
          return false;
        }
        for (int k = 0; k < pairCount; k++) {
          int b = data[p++] & 0xFF;

          // High nibble FIRST (signed 4-bit delta, wrapping modulo 128)
          int n1 = (b >>> 4) & 0x0F;
          int d1 = (n1 >= 8) ? (n1 - 16) : n1;
          acc = (acc + d1) & 0x7F;
          sample = codec1ToPcm16(acc);
          wav[outPos++] = (byte) (sample & 0xFF);
          wav[outPos++] = (byte) ((sample >>> 8) & 0xFF);

          // Low nibble SECOND (signed 4-bit delta, wrapping modulo 128)
          int n2 = b & 0x0F;
          int d2 = (n2 >= 8) ? (n2 - 16) : n2;
          acc = (acc + d2) & 0x7F;
          sample = codec1ToPcm16(acc);
          wav[outPos++] = (byte) (sample & 0xFF);
          wav[outPos++] = (byte) ((sample >>> 8) & 0xFF);
        }
        samplesEmitted += pairCount * 2;
      }
    }

    // 3. Exact-end verification
    return (samplesEmitted == n && p == blockEnd);
  }

  /**
  **********************************************************************************************
  Converts a 7-bit centered Codec 1 accumulator to signed 16-bit PCM.
  **********************************************************************************************
  **/
  private static short codec1ToPcm16(int acc) {
    return (short) (((acc - 0x40) << 9) & 0xFFFF);
  }

  /**
  **********************************************************************************************
  Codec 2: 4-bit IMA ADPCM with 3-byte block header (sample_bytes != 1 && compression_type != 0).
  **********************************************************************************************
  **/
  private static boolean decodeCodec2Block(byte[] data, int blockStart, int blockEnd, int n, byte[] wav, int outPos) {
    int expectedBytes = 3 + (n >>> 1);
    if (blockEnd - blockStart < expectedBytes) {
      return false;
    }

    // 3-byte block header: int16 LE predictor, uint8 step_index (0..88)
    int predictor = readS16LE(data, blockStart);
    int stepIndex = data[blockStart + 2] & 0xFF;
    if (stepIndex > 88) {
      return false;
    }

    // Emit initial predictor directly as sample 0
    wav[outPos++] = (byte) (predictor & 0xFF);
    wav[outPos++] = (byte) ((predictor >>> 8) & 0xFF);

    int rem = n - 1;
    int p = blockStart + 3;

    while (rem > 0) {
      int b = data[p++] & 0xFF;

      // LOW nibble FIRST, HIGH nibble SECOND; stop when rem == 0 (trailing high nibble is padding)
      for (int half = 0; half < 2 && rem > 0; half++) {
        int nibble = (half == 0) ? (b & 0x0F) : ((b >>> 4) & 0x0F);

        int step = IMA_STEP_TABLE[stepIndex];
        int diff = step >> 3;
        if ((nibble & 4) != 0) {
          diff += step;
        }
        if ((nibble & 2) != 0) {
          diff += step >> 1;
        }
        if ((nibble & 1) != 0) {
          diff += step >> 2;
        }
        if ((nibble & 8) != 0) {
          diff = -diff;
        }

        predictor += diff;
        if (predictor < -32768) {
          predictor = -32768;
        }
        else if (predictor > 32767) {
          predictor = 32767;
        }

        stepIndex += IMA_INDEX_TABLE[nibble];
        if (stepIndex < 0) {
          stepIndex = 0;
        }
        else if (stepIndex > 88) {
          stepIndex = 88;
        }

        wav[outPos++] = (byte) (predictor & 0xFF);
        wav[outPos++] = (byte) ((predictor >>> 8) & 0xFF);
        rem--;
      }
    }

    return true;
  }

  /**
  **********************************************************************************************
  Codec 3: 8-bit Tagged Absolute / Delta PCM (sample_bytes != 1 && compression_type == 0).
  **********************************************************************************************
  **/
  private static boolean decodeCodec3Block(byte[] data, int blockStart, int blockEnd, int n, byte[] wav, int outPos) {
    if (blockEnd - blockStart < n) {
      return false;
    }

    int acc = 0;
    int p = blockStart;

    for (int k = 0; k < n; k++) {
      int b = data[p++] & 0xFF;

      // Signed 7-bit two's-complement integer (-64..+63)
      int s7 = b & 0x7F;
      if (s7 >= 64) {
        s7 -= 128;
      }

      if ((b & 0x80) != 0) {
        // Absolute 7-bit signed sample: s7 * 512
        acc = (short) (s7 << 9);
      }
      else {
        // 7-bit signed delta scaled by 32, wrapping 16-bit two's-complement addition
        int delta = (short) (s7 << 5);
        acc = (short) ((acc + delta) & 0xFFFF);
      }

      wav[outPos++] = (byte) (acc & 0xFF);
      wav[outPos++] = (byte) ((acc >>> 8) & 0xFF);
    }

    return true;
  }

  /**
  **********************************************************************************************
  Writes a standard 44-byte RIFF/WAVE PCM header (16-bit signed LE mono) at offset 0 of wav.
  **********************************************************************************************
  **/
  private static void writeWavHeader(byte[] wav, int sampleRate, int pcmBytes) {
    // "RIFF"
    wav[0] = 'R';
    wav[1] = 'I';
    wav[2] = 'F';
    wav[3] = 'F';
    // Chunk size = 36 + dataLength
    writeU32LE(wav, 4, 36 + pcmBytes);
    // "WAVE"
    wav[8] = 'W';
    wav[9] = 'A';
    wav[10] = 'V';
    wav[11] = 'E';
    // "fmt "
    wav[12] = 'f';
    wav[13] = 'm';
    wav[14] = 't';
    wav[15] = ' ';
    // Subchunk1Size = 16 (PCM)
    writeU32LE(wav, 16, 16);
    // AudioFormat = 1 (PCM)
    writeU16LE(wav, 20, 1);
    // NumChannels = 1 (mono)
    writeU16LE(wav, 22, 1);
    // SampleRate
    writeU32LE(wav, 24, sampleRate);
    // ByteRate = sampleRate * channels * (bitsPerSample / 8)
    writeU32LE(wav, 28, sampleRate * 2);
    // BlockAlign = channels * (bitsPerSample / 8)
    writeU16LE(wav, 32, 2);
    // BitsPerSample = 16
    writeU16LE(wav, 34, 16);
    // "data"
    wav[36] = 'd';
    wav[37] = 'a';
    wav[38] = 't';
    wav[39] = 'a';
    // Subchunk2Size = pcmBytes
    writeU32LE(wav, 40, pcmBytes);
  }

  private static int readU16LE(byte[] b, int off) {
    return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
  }

  private static short readS16LE(byte[] b, int off) {
    return (short) ((b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8));
  }

  private static int readS32LE(byte[] b, int off) {
    return (b[off] & 0xFF)
        | ((b[off + 1] & 0xFF) << 8)
        | ((b[off + 2] & 0xFF) << 16)
        | ((b[off + 3] & 0xFF) << 24);
  }

  private static long readU32LE(byte[] b, int off) {
    return readS32LE(b, off) & 0xFFFFFFFFL;
  }

  private static void writeU16LE(byte[] b, int off, int value) {
    b[off] = (byte) (value & 0xFF);
    b[off + 1] = (byte) ((value >>> 8) & 0xFF);
  }

  private static void writeU32LE(byte[] b, int off, int value) {
    b[off] = (byte) (value & 0xFF);
    b[off + 1] = (byte) ((value >>> 8) & 0xFF);
    b[off + 2] = (byte) ((value >>> 16) & 0xFF);
    b[off + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  @Override
  public PreviewPanel read(File source) {
    FileManipulator fm = null;
    try {
      fm = new FileManipulator(source, false);
      return read(fm);
    }
    catch (Throwable t) {
      ErrorLogger.log(t);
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

  /**
  **********************************************************************************************
  Reads a SOUN resource from the FileManipulator, decodes it to WAV, and returns a PreviewPanel_Audio.
  **********************************************************************************************
  **/
  @Override
  public PreviewPanel read(FileManipulator fm) {
    AudioInputStream stream = null;
    Clip sound = null;
    try {

      long remaining = fm.getRemainingLength();
      if (remaining < HEADER_SIZE || remaining > MAX_INPUT_BYTES) {
        return null;
      }

      byte[] data = fm.readBytes((int) remaining);
      byte[] wavData = decodeToWav(data);
      if (wavData == null) {
        return null;
      }

      stream = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wavData));
      AudioFormat format = stream.getFormat();
      long frameLength = stream.getFrameLength();
      long bufferBytes = frameLength * (long) format.getFrameSize();
      if (bufferBytes <= 0L || bufferBytes > Integer.MAX_VALUE) {
        return null;
      }

      Info info = new Info(Clip.class, format, (int) bufferBytes);
      sound = (Clip) AudioSystem.getLine(info);
      sound.open(stream);

      PreviewPanel_Audio preview = new PreviewPanel_Audio(sound);
      sound = null; // Ownership transferred to PreviewPanel_Audio
      return preview;

    }
    catch (UnsupportedAudioFileException e) {
      ErrorLogger.log("[Viewer_SHOP_SOUN_NUOS] Could not open audio file");
      return null;
    }
    catch (Throwable t) {
      logError(t);
      return null;
    }
    finally {
      if (stream != null) {
        try {
          stream.close();
        }
        catch (Throwable ignored) {
        }
      }
      if (sound != null) {
        try {
          sound.close();
        }
        catch (Throwable ignored) {
        }
      }
    }
  }

  /**
  **********************************************************************************************
  
  **********************************************************************************************
  **/
  @Override
  public void write(PreviewPanel preview, FileManipulator fm) {
  }

}
