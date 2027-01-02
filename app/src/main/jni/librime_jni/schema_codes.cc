// SPDX-License-Identifier: GPL-3.0-or-later
#include "schema_codes.h"
#include <rime/dict/reverse_lookup_dictionary.h>
#include <rime/gear/reverse_lookup_translator.h>
#include <rime/gear/translator_commons.h>
#include <rime/schema.h>
#include <rime/ticket.h>

namespace trime {
namespace {
using namespace rime;

string MainTranslator(Config* config) {
  string first;
  if (auto translators = config->GetList("engine/translators")) {
    for (size_t i = 0; i < translators->size(); ++i) {
      auto value = translators->GetValueAt(i);
      if (!value) continue;
      const string prescription = value->str();
      const auto at = prescription.find('@');
      const string kind = prescription.substr(0, at);
      const string ns = at == string::npos ? "translator" : prescription.substr(at + 1);
      string dictionary;
      if ((kind != "script_translator" && kind != "table_translator") ||
          !config->GetString(ns + "/dictionary", &dictionary) || dictionary.empty()) continue;
      if (ns == "translator") return ns;
      if (first.empty()) first = ns;
    }
  }
  return first.empty() ? "translator" : first;
}

struct ReverseConfig { string ns, default_target; };

ReverseConfig ReverseTranslator(Config* config, const string& main) {
  string first;
  if (auto translators = config->GetList("engine/translators")) {
    for (size_t i = 0; i < translators->size(); ++i) {
      auto value = translators->GetValueAt(i);
      if (!value) continue;
      const string prescription = value->str();
      const auto at = prescription.find('@');
      if (prescription.substr(0, at) != "reverse_lookup_translator") continue;
      string ns = at == string::npos ? "reverse_lookup" : prescription.substr(at + 1);
      if (ns == "translator") ns = "reverse_lookup";
      string target = "translator";
      config->GetString(ns + "/target", &target);
      if (target == main) return {ns, "translator"};
      if (first.empty()) first = ns;
    }
  }
  return first.empty() ? ReverseConfig{"reverse_lookup", main}
                       : ReverseConfig{first, "translator"};
}
// librime@3593033 (gitlink) does not yet expose ReverseLookupTranslator::LookupCodes
// that upstream 56d8a7b's schema_codes.cc calls. Use the same comment path as
// ReverseLookupTranslation::Peek(): ReverseLookupDictionary::ReverseLookup()
// followed by the namespace's comment_formatter(). No speller/algebra or Prism
// input variants are expanded.
std::vector<std::string> LookupCodes(const Ticket& ticket,
                                     const std::vector<std::string>& words,
                                     const std::string& default_target) {
  std::vector<std::string> result(words.size());
  if (!ticket.schema) return result;
  Config* config = ticket.schema->config();
  if (!config) return result;
  string ns = ticket.name_space;
  if (ns == "translator") ns = "reverse_lookup";
  string target = default_target;
  config->GetString(ns + "/target", &target);
  if (target.empty()) target = "translator";
  auto* rev_component = ReverseLookupDictionary::Require("reverse_lookup_dictionary");
  if (!rev_component) return result;
  an<ReverseLookupDictionary> rev_dict(
      rev_component->Create(Ticket(ticket.schema, target)));
  if (!rev_dict || !rev_dict->Load()) return result;
  TranslatorOptions options(Ticket(ticket.schema, ns));
  for (size_t i = 0; i < words.size(); ++i) {
    string tips;
    if (rev_dict->ReverseLookup(words[i], &tips)) {
      options.comment_formatter().Apply(&tips);
      result[i] = tips;
    }
  }
  return result;
}
}  // namespace

std::vector<std::string> HandwritingCodes(rime::Schema* schema, const std::vector<std::string>& words) {
  using namespace rime;
  if (!schema || words.size() > 5) return vector<string>(words.size());
  Config* config = schema->config();
  if (!config) return vector<string>(words.size());
  const string main = MainTranslator(config);
  const auto reverse = ReverseTranslator(config, main);
  auto texts = words;
  for (auto& text : texts) if (text.size() > 128) text.clear();
  // Share the native reverse translator's exact comment path. Do not expand
  // speller/algebra or Prism input variants into additional displayed codes.
  return LookupCodes(Ticket(schema, reverse.ns), texts, reverse.default_target);
}
}  // namespace trime
