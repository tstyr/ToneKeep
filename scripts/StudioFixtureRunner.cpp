#include "../app/src/main/cpp/studio/voice.h"
#include <exception>
#include <iostream>
#include <string>

int main(int argc, char **argv) {
    if (argc != 9) return 2;
    try {
        auto active = [](double) { return true; };
        const int rate = std::stoi(argv[3]), channels = std::stoi(argv[4]);
        if (std::string(argv[5]) == "correct") {
            tonekeep::correctVoice(argv[1], argv[2], argv[6], rate, channels, true, active);
        } else {
            tonekeep::renderVoice(argv[1], argv[2], rate, channels,
                    std::stod(argv[5]), std::stod(argv[6]), static_cast<tonekeep::Formants>(std::stoi(argv[7])),
                    std::stod(argv[8]), active);
        }
    } catch (const std::exception &error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
