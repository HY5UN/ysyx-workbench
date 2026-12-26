#include "cpu.h"
#include <iostream>

using Report = std::map<std::string, u64>;

void report(std::ostream &out, const Report &values) {
    const char *sep = "\n";
    out << "{";
    for (const auto &[key, value] : values) {
        out << sep << "  \"" << key << "\": " << value;
        sep = ",\n";
    }
    out << "\n}\n";
}

int main(int argc, char **argv) try {
    Config config;
    if (argc == 2 && std::string(argv[1]) == "--defaults") {
        Report defaults;
        for (auto [key, value] : config.fields()) defaults[key] = *value;
        report(std::cout, defaults);
        return 0;
    }
    if (argc < 2)
        throw std::invalid_argument("usage: perfsim image.bin [stats.json] [key=value ...]");
    int arg = 2;
    const char *path = nullptr;
    if (arg < argc && std::string(argv[arg]).find('=') == std::string::npos) path = argv[arg++];
    for (; arg < argc; ++arg) config.set(argv[arg]);
    config.validate();

    CPU cpu(argv[1], config);
    cpu.run();
    const auto stats = cpu.counters();
    report(std::cout, stats);
    if (path) {
        std::ofstream out(path);
        report(out, stats);
        if (!out.flush()) throw std::runtime_error("cannot write stats");
    }
    return 0;
} catch (const std::invalid_argument &e) {
    std::cerr << "perfsim: " << e.what() << '\n';
    return 2;
} catch (const std::exception &e) {
    std::cerr << "perfsim: " << e.what() << '\n';
    return 1;
}
