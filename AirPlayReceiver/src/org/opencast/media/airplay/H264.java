package org.opencast.media.airplay;

/** Just enough H.264 SPS parsing to learn the picture size. */
final class H264 {
    private H264() {
    }

    private static final class Bits {
        final byte[] d;
        int pos;        // in bits

        Bits(byte[] d) {
            this.d = d;
        }

        int bit() {
            if ((pos >> 3) >= d.length) throw new IndexOutOfBoundsException();
            int v = (d[pos >> 3] >> (7 - (pos & 7))) & 1;
            pos++;
            return v;
        }

        int bits(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) v = (v << 1) | bit();
            return v;
        }

        int ue() {
            int zeros = 0;
            while (bit() == 0) {
                if (++zeros > 31) throw new IndexOutOfBoundsException();
            }
            return (1 << zeros) - 1 + (zeros == 0 ? 0 : bits(zeros));
        }

        int se() {
            int v = ue();
            return (v & 1) != 0 ? (v + 1) / 2 : -(v / 2);
        }
    }

    /** @return {width, height} from the SPS NAL at d[start, end) (header byte included), or null. */
    static int[] dimensions(byte[] d, int start, int end) {
        try {
            // Strip emulation prevention bytes (00 00 03 -> 00 00), skip the NAL header.
            byte[] r = new byte[end - start];
            int n = 0, zeros = 0;
            for (int i = start + 1; i < end; i++) {
                byte b = d[i];
                if (zeros >= 2 && b == 3) {
                    zeros = 0;
                    continue;
                }
                zeros = b == 0 ? zeros + 1 : 0;
                r[n++] = b;
            }
            byte[] rbsp = new byte[n];
            System.arraycopy(r, 0, rbsp, 0, n);
            Bits s = new Bits(rbsp);
            int profile = s.bits(8);
            s.bits(16);                         // constraint flags, level
            s.ue();                             // sps id
            int chroma = 1;
            if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44
                    || profile == 83 || profile == 86 || profile == 118 || profile == 128 || profile == 138
                    || profile == 139 || profile == 134 || profile == 135) {
                chroma = s.ue();
                if (chroma == 3) s.bit();
                s.ue();
                s.ue();
                s.bit();
                if (s.bit() == 1) {             // scaling matrix
                    int lists = chroma != 3 ? 8 : 12;
                    for (int i = 0; i < lists; i++) {
                        if (s.bit() == 1) {
                            int size = i < 6 ? 16 : 64;
                            int last = 8, next = 8;
                            for (int j = 0; j < size; j++) {
                                if (next != 0) next = (last + s.se() + 256) % 256;
                                last = next == 0 ? last : next;
                            }
                        }
                    }
                }
            }
            s.ue();                             // log2_max_frame_num
            int pocType = s.ue();
            if (pocType == 0) {
                s.ue();
            } else if (pocType == 1) {
                s.bit();
                s.se();
                s.se();
                int cycle = s.ue();
                for (int i = 0; i < cycle; i++) s.se();
            }
            s.ue();                             // max_num_ref_frames
            s.bit();
            int widthMbs = s.ue() + 1;
            int heightMapUnits = s.ue() + 1;
            int frameMbsOnly = s.bit();
            if (frameMbsOnly == 0) s.bit();
            s.bit();
            int cropL = 0, cropR = 0, cropT = 0, cropB = 0;
            if (s.bit() == 1) {
                cropL = s.ue();
                cropR = s.ue();
                cropT = s.ue();
                cropB = s.ue();
            }
            int subW = chroma == 0 || chroma == 3 ? 1 : 2;
            int subH = chroma == 1 ? 2 : 1;
            if (chroma == 0) subH = 1;
            int unitY = subH * (2 - frameMbsOnly);
            int w = widthMbs * 16 - subW * (cropL + cropR);
            int h = (2 - frameMbsOnly) * heightMapUnits * 16 - unitY * (cropT + cropB);
            if (w < 16 || h < 16 || w > 8192 || h > 8192) return null;
            return new int[]{w, h};
        } catch (RuntimeException e) {
            return null;
        }
    }
}
