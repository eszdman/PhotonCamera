//
// Created by eszdman on 21.11.2026.
//

#pragma once

#include "KomputeNode.hpp"
#include <memory>
#include <utility>
#include <vector>

namespace photon::esd4d {

template <typename State>
class KomputePipeline {
  public:
    template <typename Node, typename... Args>
    void add(const char* name, Args&&... args) {
        nodes_.push_back({name, std::make_unique<Node>(std::forward<Args>(args)...)});
    }

    // Keep the shot's configured node alive until the graph has finished.
    template <typename Node>
    void add(const char* name, const Node& configured) {
        struct Entry final : KomputeNode<State> {
            explicit Entry(const Node& node) : node(node) {}
            void run(State& state) override { node.run(state); }
            Node node;
        };
        nodes_.push_back({name, std::make_unique<Entry>(configured)});
    }

    void runAll(State& state) {
        for (auto& entry : nodes_) entry.node->run(state);
    }

    template <typename Run>
    void forEachNode(Run run) {
        for (auto& entry : nodes_) run(entry.name, *entry.node);
    }

  private:
    struct NamedNode { const char* name; std::unique_ptr<KomputeNode<State>> node; };
    std::vector<NamedNode> nodes_;
};

} // namespace photon::esd4d
