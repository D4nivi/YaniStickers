#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "opus.h"

namespace {

constexpr const char* kLogTag = "YaniOpusJni";
constexpr int kSampleRate = 48000;
constexpr int kChannels = 1;
constexpr int kFrameSamples = 960;           // 20 ms a 48 kHz
constexpr int kMaxUsefulSamples = 480000;    // 10 s exactos a 48 kHz
constexpr int kMaxPacketBytes = 4000;
constexpr int kMaxPacketsPerPage = 25;       // 0.5 s por página
constexpr int kMaxSegmentsPerPage = 255;
constexpr uint32_t kStreamSerial = 0x59414E49u; // "YANI"

uint32_t ComputeOggCrc32(const uint8_t* data, size_t len) {
    static const std::array<uint32_t, 256> kTable = []() {
        std::array<uint32_t, 256> table{};
        for (uint32_t i = 0; i < 256u; ++i) {
            uint32_t r = i << 24;
            for (int bit = 0; bit < 8; ++bit) {
                if ((r & 0x80000000u) != 0u) {
                    r = (r << 1) ^ 0x04C11DB7u;
                } else {
                    r <<= 1;
                }
            }
            table[i] = r;
        }
        return table;
    }();

    uint32_t crc = 0u;
    for (size_t i = 0; i < len; ++i) {
        crc = (crc << 8) ^ kTable[((crc >> 24) & 0xFFu) ^ data[i]];
    }
    return crc;
}

void AppendUInt16LE(std::vector<uint8_t>& out, uint16_t value) {
    out.push_back(static_cast<uint8_t>(value & 0xFFu));
    out.push_back(static_cast<uint8_t>((value >> 8) & 0xFFu));
}

void AppendUInt32LE(std::vector<uint8_t>& out, uint32_t value) {
    out.push_back(static_cast<uint8_t>(value & 0xFFu));
    out.push_back(static_cast<uint8_t>((value >> 8) & 0xFFu));
    out.push_back(static_cast<uint8_t>((value >> 16) & 0xFFu));
    out.push_back(static_cast<uint8_t>((value >> 24) & 0xFFu));
}

void AppendUInt64LE(std::vector<uint8_t>& out, uint64_t value) {
    for (int shift = 0; shift < 64; shift += 8) {
        out.push_back(static_cast<uint8_t>((value >> shift) & 0xFFu));
    }
}

size_t PacketSegmentCount(size_t packetSize) {
    return (packetSize / 255u) + 1u;
}

/**
 * Escribe una página Ogg completa (RFC 3533) con CRC-32 válido y paquetes completos.
 */
void WriteOggPage(
    std::vector<uint8_t>& out,
    uint8_t headerType,
    uint64_t granulePosition,
    uint32_t serialNumber,
    uint32_t pageSequence,
    const std::vector<std::vector<uint8_t>>& packets
) {
    std::vector<uint8_t> lacing;
    lacing.reserve(packets.size() * 2u);
    size_t totalPayloadBytes = 0u;

    for (const auto& packet : packets) {
        size_t remaining = packet.size();
        while (remaining >= 255u) {
            lacing.push_back(255u);
            remaining -= 255u;
        }
        lacing.push_back(static_cast<uint8_t>(remaining));
        totalPayloadBytes += packet.size();
    }

    const size_t pageStart = out.size();
    out.reserve(pageStart + 27u + lacing.size() + totalPayloadBytes);

    // Patrón de captura "OggS"
    out.push_back('O');
    out.push_back('g');
    out.push_back('g');
    out.push_back('S');
    out.push_back(0u); // Versión de estructura de flujo
    out.push_back(headerType);
    AppendUInt64LE(out, granulePosition);
    AppendUInt32LE(out, serialNumber);
    AppendUInt32LE(out, pageSequence);

    const size_t crcOffset = out.size();
    AppendUInt32LE(out, 0u); // Placeholder para calcular el CRC-32

    out.push_back(static_cast<uint8_t>(lacing.size()));
    out.insert(out.end(), lacing.begin(), lacing.end());
    for (const auto& packet : packets) {
        out.insert(out.end(), packet.begin(), packet.end());
    }

    const uint32_t crc = ComputeOggCrc32(out.data() + pageStart, out.size() - pageStart);
    out[crcOffset] = static_cast<uint8_t>(crc & 0xFFu);
    out[crcOffset + 1u] = static_cast<uint8_t>((crc >> 8) & 0xFFu);
    out[crcOffset + 2u] = static_cast<uint8_t>((crc >> 16) & 0xFFu);
    out[crcOffset + 3u] = static_cast<uint8_t>((crc >> 24) & 0xFFu);
}

std::vector<uint8_t> BuildOpusHeadPacket(uint16_t preSkip) {
    std::vector<uint8_t> head;
    head.reserve(19u);
    const char magic[8] = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};
    head.insert(head.end(), magic, magic + 8);
    head.push_back(1u);                              // Version = 1
    head.push_back(static_cast<uint8_t>(kChannels)); // Mono
    AppendUInt16LE(head, preSkip);
    AppendUInt32LE(head, static_cast<uint32_t>(kSampleRate));
    AppendUInt16LE(head, 0u);                        // Output gain = 0 dB
    head.push_back(0u);                              // Channel mapping family = 0 (mono/stereo)
    return head;
}

std::vector<uint8_t> BuildOpusTagsPacket() {
    static constexpr const char* kVendor = "YaniStickers";
    const uint32_t vendorLen = static_cast<uint32_t>(std::strlen(kVendor));
    std::vector<uint8_t> tags;
    tags.reserve(8u + 4u + vendorLen + 4u);
    const char magic[8] = {'O', 'p', 'u', 's', 'T', 'a', 'g', 's'};
    tags.insert(tags.end(), magic, magic + 8);
    AppendUInt32LE(tags, vendorLen);
    tags.insert(tags.end(), kVendor, kVendor + vendorLen);
    AppendUInt32LE(tags, 0u); // 0 comentarios de usuario
    return tags;
}

}  // namespace

extern "C" {

JNIEXPORT jbyteArray JNICALL
Java_io_github_danivi_yanistickers_data_audio_NativeOpusEncoder_nativeEncodeMono48kPcm(
    JNIEnv* env,
    jobject /*thiz*/,
    jshortArray pcmSamples,
    jint bitrateBps
) {
    if (pcmSamples == nullptr) {
        return nullptr;
    }

    const jsize sampleCount = env->GetArrayLength(pcmSamples);
    if (sampleCount <= 0 || sampleCount > kMaxUsefulSamples) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "Número de muestras PCM fuera de rango: %d",
            static_cast<int>(sampleCount)
        );
        return nullptr;
    }

    std::vector<opus_int16> pcm(static_cast<size_t>(sampleCount));
    env->GetShortArrayRegion(pcmSamples, 0, sampleCount, pcm.data());
    if (env->ExceptionCheck()) {
        return nullptr;
    }

    int opusErr = OPUS_OK;
    OpusEncoder* encoder = opus_encoder_create(kSampleRate, kChannels, OPUS_APPLICATION_AUDIO, &opusErr);
    if (encoder == nullptr || opusErr != OPUS_OK) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "opus_encoder_create falló: %d", opusErr);
        if (encoder != nullptr) {
            opus_encoder_destroy(encoder);
        }
        return nullptr;
    }

    const opus_int32 clampedBitrate = std::clamp(static_cast<opus_int32>(bitrateBps), 6000, 128000);
    opus_encoder_ctl(encoder, OPUS_SET_BITRATE(clampedBitrate));
    opus_encoder_ctl(encoder, OPUS_SET_VBR(1));
    opus_encoder_ctl(encoder, OPUS_SET_COMPLEXITY(8));
    opus_encoder_ctl(encoder, OPUS_SET_SIGNAL(OPUS_AUTO));

    opus_int32 lookahead = 0;
    if (opus_encoder_ctl(encoder, OPUS_GET_LOOKAHEAD(&lookahead)) != OPUS_OK || lookahead < 0) {
        lookahead = 312;
    }
    const uint16_t preSkip = static_cast<uint16_t>(std::min<opus_int32>(lookahead, 65535));

    std::vector<uint8_t> oggOutput;
    oggOutput.reserve(static_cast<size_t>(sampleCount / 4));

    uint32_t pageSequence = 0u;
    // Página 0: BOS + OpusHead (ocupa 1 segmento de 19 bytes -> "OpusHead" en offset 28)
    WriteOggPage(
        oggOutput,
        0x02u,
        0u,
        kStreamSerial,
        pageSequence++,
        {BuildOpusHeadPacket(preSkip)}
    );
    // Página 1: OpusTags
    WriteOggPage(
        oggOutput,
        0x00u,
        0u,
        kStreamSerial,
        pageSequence++,
        {BuildOpusTagsPacket()}
    );

    const uint64_t finalGranule = static_cast<uint64_t>(sampleCount) + static_cast<uint64_t>(preSkip);
    const uint64_t totalFrames = (finalGranule + static_cast<uint64_t>(kFrameSamples) - 1u) /
        static_cast<uint64_t>(kFrameSamples);

    std::array<opus_int16, kFrameSamples> frameBuf{};
    std::array<uint8_t, kMaxPacketBytes> packetBuf{};
    std::vector<std::vector<uint8_t>> pagePackets;
    pagePackets.reserve(kMaxPacketsPerPage);
    size_t pageSegments = 0u;
    uint64_t pageEndGranule = 0u;

    for (uint64_t frameIdx = 0u; frameIdx < totalFrames; ++frameIdx) {
        const size_t srcOffset = static_cast<size_t>(frameIdx) * static_cast<size_t>(kFrameSamples);
        for (int i = 0; i < kFrameSamples; ++i) {
            const size_t idx = srcOffset + static_cast<size_t>(i);
            frameBuf[static_cast<size_t>(i)] = (idx < pcm.size()) ? pcm[idx] : 0;
        }

        const opus_int32 encodedLen = opus_encode(
            encoder,
            frameBuf.data(),
            kFrameSamples,
            packetBuf.data(),
            kMaxPacketBytes
        );
        if (encodedLen <= 0) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "opus_encode falló: %d", encodedLen);
            opus_encoder_destroy(encoder);
            return nullptr;
        }

        std::vector<uint8_t> packet(packetBuf.begin(), packetBuf.begin() + encodedLen);
        const size_t segs = PacketSegmentCount(packet.size());
        const bool isLastFrame = (frameIdx + 1u == totalFrames);
        const uint64_t encodedGranule = (frameIdx + 1u) * static_cast<uint64_t>(kFrameSamples);

        const bool wouldOverflowSegments = (pageSegments + segs) > static_cast<size_t>(kMaxSegmentsPerPage);
        const bool reachedBatchTarget = !isLastFrame &&
            (pagePackets.size() >= static_cast<size_t>(kMaxPacketsPerPage));

        if (!pagePackets.empty() && (wouldOverflowSegments || reachedBatchTarget)) {
            WriteOggPage(
                oggOutput,
                0x00u,
                pageEndGranule,
                kStreamSerial,
                pageSequence++,
                pagePackets
            );
            pagePackets.clear();
            pageSegments = 0u;
        }

        pagePackets.push_back(std::move(packet));
        pageSegments += segs;
        pageEndGranule = encodedGranule;

        if (isLastFrame) {
            // Página EOS con granule_position exacto = sampleCount + preSkip (end-trimming RFC 7845)
            WriteOggPage(
                oggOutput,
                0x04u,
                finalGranule,
                kStreamSerial,
                pageSequence++,
                pagePackets
            );
            pagePackets.clear();
            pageSegments = 0u;
        }
    }

    opus_encoder_destroy(encoder);

    jbyteArray out = env->NewByteArray(static_cast<jsize>(oggOutput.size()));
    if (out != nullptr && !oggOutput.empty()) {
        env->SetByteArrayRegion(
            out,
            0,
            static_cast<jsize>(oggOutput.size()),
            reinterpret_cast<const jbyte*>(oggOutput.data())
        );
    }
    return out;
}

}  // extern "C"
