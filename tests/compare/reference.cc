// Independent host runner for the official upstream ncnn graphs.
// Protocol: input RGB8 rows; output planar float32 little-endian NCHW,
// for every full padded tile in raster order. Python handles geometry.
#include <net.h>

#include <algorithm>
#include <cstdint>
#include <exception>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

static int reflect(int p, int size) {
    if (size == 1) return 0;
    while (p < 0 || p >= size)
        p = p < 0 ? -p : 2 * size - 2 - p;
    return p;
}

int main(int argc, char** argv) {
    try {
        if (argc != 10)
            throw std::invalid_argument("param weights rgb-in width height graph-scale tile halo float-out");
        const int width = std::stoi(argv[4]), height = std::stoi(argv[5]);
        const int scale = std::stoi(argv[6]), tile = std::stoi(argv[7]), halo = std::stoi(argv[8]);
        if (width < 1 || height < 1 || width > 2048 || height > 2048 ||
            (scale != 2 && scale != 4) || tile < 8 || tile > 256 || halo < 0 || halo > 64)
            throw std::invalid_argument("reference fixture dimensions out of bounds");
        std::vector<uint8_t> rgb(size_t(width) * height * 3);
        std::ifstream input(argv[3], std::ios::binary);
        if (!input.read(reinterpret_cast<char*>(rgb.data()), rgb.size()) || input.peek() != EOF)
            throw std::runtime_error("input must contain exactly W*H*3 bytes");
        std::ofstream output(argv[9], std::ios::binary);
        if (!output) throw std::runtime_error("cannot open tensor output");

        ncnn::Net net;
        net.opt.num_threads = 4;
        net.opt.lightmode = true;
        net.opt.use_vulkan_compute = false;
        net.opt.use_fp16_packed = net.opt.use_fp16_storage = net.opt.use_fp16_arithmetic = false;
        net.opt.use_bf16_storage = net.opt.use_int8_inference = false;
        if (net.load_param(argv[1]) || net.load_model(argv[2]))
            throw std::runtime_error("cannot load graph/weights");

        for (int y = 0; y < height; y += tile) {
            for (int x = 0; x < width; x += tile) {
                const int w = std::min(tile, width - x) + 2 * halo;
                const int h = std::min(tile, height - y) + 2 * halo;
                ncnn::Mat image(w, h, 3, sizeof(float), 1);
                if (image.empty()) throw std::runtime_error("could not allocate tensor");
                for (int c = 0; c < 3; ++c) {
                    auto plane = image.channel(c);
                    for (int row = 0; row < h; ++row) {
                        const auto* src = rgb.data() + size_t(reflect(y + row - halo, height)) * width * 3;
                        auto* dst = plane.row(row);
                        for (int col = 0; col < w; ++col)
                            dst[col] = src[3 * reflect(x + col - halo, width) + c] * (1.f / 255.f);
                    }
                }
                auto ex = net.create_extractor();
                ncnn::Mat feat;
                if (ex.input("data", image) || ex.extract("output", feat))
                    throw std::runtime_error("graph execution failed");
                if (feat.empty() || feat.w != w * scale || feat.h != h * scale || feat.c != 3 ||
                    feat.elempack != 1 || feat.elemsize != sizeof(float))
                    throw std::runtime_error("unexpected reference graph output");
                for (int c = 0; c < 3; ++c) {
                    const auto plane = feat.channel(c);
                    for (int row = 0; row < feat.h; ++row)
                        output.write(reinterpret_cast<const char*>(plane.row(row)), feat.w * sizeof(float));
                }
                if (!output) throw std::runtime_error("could not write tensor output");
            }
        }
        output.close();
        if (!output) throw std::runtime_error("could not close tensor output");
        return 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 2;
    }
}
