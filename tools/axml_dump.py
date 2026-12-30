import struct, sys

def parse(path):
    d = open(path,'rb').read()
    # chunk header: type(2) hdrSize(2) size(4)
    def chunk_type(off): return struct.unpack_from('<H', d, off)[0]
    def chunk_size(off): return struct.unpack_from('<I', d, off+4)[0]
    strings = []
    res_ids = []
    out = []
    # find string pool chunk
    off = 8
    while off < len(d):
        t = chunk_type(off); sz = chunk_size(off)
        if t == 0x0001:  # string pool
            hs = struct.unpack_from('<H', d, off+2)[0]
            cnt = struct.unpack_from('<I', d, off+8)[0]
            flags = struct.unpack_from('<I', d, off+16)[0]
            sstart = struct.unpack_from('<I', d, off+20)[0]
            utf8 = (flags & 0x100) != 0
            offs = struct.unpack_from('<%dI' % cnt, d, off+hs)
            base = off + sstart
            for o in offs:
                p = base + o
                if utf8:
                    # utf16 len (1-2 bytes), utf8 len (1-2), bytes, 0
                    l = d[p]; p += 1
                    if l & 0x80: l = ((l & 0x7f) << 8) | d[p]; p += 1
                    l2 = d[p]; p += 1
                    if l2 & 0x80: l2 = ((l2 & 0x7f) << 8) | d[p]; p += 1
                    strings.append(d[p:p+l2].decode('utf-8', 'replace'))
                else:
                    l = struct.unpack_from('<H', d, p)[0]; p += 2
                    if l & 0x8000:
                        l = ((l & 0x7fff) << 16) | struct.unpack_from('<H', d, p)[0]; p += 2
                    strings.append(d[p:p+2*l].decode('utf-16-le', 'replace'))
        elif t == 0x0180:  # resource map
            n = (sz - 8)//4
            res_ids = struct.unpack_from('<%dI' % n, d, off+8)
        elif t == 0x0102:  # start element
            line = struct.unpack_from('<I', d, off+8)[0]
            ns_i, name_i = struct.unpack_from('<ii', d, off+16)
            attr_start, attr_size, attr_count = struct.unpack_from('<HHH', d, off+24)
            name = strings[name_i] if 0 <= name_i < len(strings) else '?'
            attrs = []
            for i in range(attr_count):
                a = off + 16 + attr_start + i*attr_size
                ans, aname, araw = struct.unpack_from('<iii', d, a)
                vsize = struct.unpack_from('<H', d, a+12)[0]
                res0 = d[a+14]; dtype = d[a+15]
                data = struct.unpack_from('<i', d, a+16)[0]
                nm = strings[aname] if 0 <= aname < len(strings) else '?'
                nsn = strings[ans] if 0 <= ans < len(strings) else ''
                if dtype == 0x03: val = strings[data] if 0 <= data < len(strings) else '?'
                elif dtype in (0x10, 0x11, 0x12): val = str(data)
                elif dtype == 0x01: val = 'ref:0x%08x' % data
                elif dtype == 0x02: val = 'attr:0x%08x' % data
                elif dtype == 0x04: val = 'float:%r' % struct.unpack('<f', struct.pack('<i', data))[0]
                elif dtype == 0x1c: val = 'color:0x%08x' % data
                else: val = '%s:0x%08x' % (dtype, data)
                attrs.append('%s%s=%s' % ((nsn+':' if nsn else ''), nm, val))
            out.append('<%s %s>' % (name, ' '.join(attrs)))
        elif t == 0x0103:
            out.append('</...>')
        off += sz if sz >= 8 else 8
    return out

if __name__ == '__main__':
    txt = parse(sys.argv[1])
    print('\n'.join(txt))
