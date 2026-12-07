//
// Created by eszdman on 21.11.2026.
//

#pragma once

#include <memory>
#include <utility>
#include <vector>

namespace photon::gpu {

template <typename State>
class KomputeNode {
  public:
    virtual ~KomputeNode() = default;
    virtual void run(State& state) = 0;
};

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

    // A factory exposes its argument types while the concrete node stays in its translation unit.
    template <class Signature> struct Factory;

    template <class... Params> struct Factory<void(Params...)> {
        const char* name;
        void (*append)(KomputePipeline&, const char*, Params...);

        template <class Node> static constexpr Factory bind(const char* name) {
            return {name, [](KomputePipeline& graph, const char* label, Params... params) {
                graph.template add<Node>(label, std::forward<Params>(params)...);
            }};
        }
    };

    template <class... Params, class... Args>
    void add(const Factory<void(Params...)>& factory, Args&&... args) {
        factory.append(*this, factory.name, std::forward<Args>(args)...);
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

} // namespace photon::gpu

// CMake uses Parameters to declare node::Name in the owning graph's catalog.
// The class keyword selects the implementation type even though its factory has the same name.
#define PHOTON_NODE(Name, Parameters) \
    constexpr decltype(node::Name) node::Name = decltype(node::Name)::bind<class Name>(#Name)
