//
// Copyright RIME Developers
// Distributed under the BSD License
//
// 2011-05-16 Zou Xu <zouivex@gmail.com>
// 2012-01-26 GONG Chen <chen.sst@gmail.com>  spelling algebra support
//
#include <cstddef>
#include <cstring>
#include <limits>
#include <queue>

#include <rime/algo/algebra.h>
#include <rime/dict/prism.h>

namespace rime {

namespace {

struct node_t {
  node_t(size_t node_pos, size_t key_length)
      : node_pos(node_pos), key_length(key_length) {}

  size_t node_pos;
  size_t key_length;
};

// 在 SpellingDescriptor::type 的高位記錄 is_correction, 避開符號位
const int32_t kTypeIsCorrectionMask = 1 << 30;
const int32_t kSpellingTypeMask = ~kTypeIsCorrectionMask;

}  // namespace

const char kPrismFormat[] = "Rime::Prism/5.0";

SpellingAccessor::SpellingAccessor(prism::SpellingMap* spelling_map,
                                   SyllableId spelling_id)
    : spelling_id_(spelling_id), iter_(nullptr), end_(nullptr) {
  if (spelling_map &&
      spelling_id < static_cast<SyllableId>(spelling_map->size)) {
    iter_ = spelling_map->at[spelling_id].begin();
    end_ = spelling_map->at[spelling_id].end();
  }
}

bool SpellingAccessor::Next() {
  if (exhausted())
    return false;
  if (!iter_) {
    spelling_id_ = -1;
  } else {
    ++iter_;
    if (iter_ >= end_)
      spelling_id_ = -1;
  }
  return exhausted();
}

bool SpellingAccessor::exhausted() const {
  return spelling_id_ == -1;
}

SyllableId SpellingAccessor::syllable_id() const {
  if (iter_ && iter_ < end_)
    return iter_->syllable_id;
  else
    return spelling_id_;
}

SpellingProperties SpellingAccessor::properties() const {
  SpellingProperties props;
  if (iter_ && iter_ < end_) {
    int32_t packed_type = iter_->type;
    props.type = static_cast<SpellingType>(packed_type & kSpellingTypeMask);
    props.is_correction = (packed_type & kTypeIsCorrectionMask) != 0;
    props.credibility = iter_->credibility;
    if (!iter_->tips.empty())
      props.tips = iter_->tips.c_str();
  }
  return props;
}

Prism::Prism(const path& file_path)
    : MappedFile(file_path), trie_(new Darts::DoubleArray) {}

bool Prism::Load() {
  LOG(INFO) << "loading prism file: " << file_path();

  if (IsOpen())
    Close();
  metadata_ = nullptr;
  spelling_map_ = nullptr;
  format_ = 0;
  trie_->clear();

  std::error_code ec;
  constexpr size_t legacy_header = offsetof(prism::Metadata, max_key_length);
  if (std::filesystem::file_size(file_path(), ec) < legacy_header || ec ||
      !OpenReadOnly()) {
    LOG(ERROR) << "error opening prism file '" << file_path() << "'.";
    return false;
  }

  auto* header = Find<prism::Metadata>(0);
  if (!header || file_size() < legacy_header) {
    LOG(ERROR) << "metadata not found.";
    Close();
    return false;
  }
  // The v3/v4 trie starts where v5 stores max_key_length. Never read that
  // field from a legacy mapping, even when the file is larger than the header.
  if (!std::memchr(header->format, '\0', sizeof(header->format))) {
    LOG(ERROR) << "unterminated prism format: " << file_path();
    Close();
    return false;
  }
  if (!std::strcmp(header->format, kPrismFormat))
    format_ = 5;
  else if (!std::strcmp(header->format, "Rime::Prism/4.0"))
    format_ = 4;
  else if (!std::strcmp(header->format, "Rime::Prism/3.0"))
    format_ = 3;
  else {
    LOG(ERROR) << "unsupported prism format: " << file_path();
    Close();
    return false;
  }
  const size_t header_size = has_legacy_header() ? legacy_header : sizeof(*header);
  // OffsetPtr stores a signed displacement relative to the field itself.
  // Check it before constructing a pointer into the mapped file.
  auto offset = [](const auto& field, size_t position) -> size_t {
    int32_t displacement;
    std::memcpy(&displacement, &field, sizeof(displacement));
    return displacement > 0 ? position + displacement : 0;
  };
  const size_t array_offset = offset(header->double_array,
                                     offsetof(prism::Metadata, double_array));
  const size_t array_size = header->double_array_size;
  if (array_offset < header_size || array_offset > file_size() ||
      array_offset % trie_->unit_size() || !array_size ||
      array_size > (file_size() - array_offset) / trie_->unit_size() ||
      !std::memchr(header->alphabet, 0, sizeof(header->alphabet))) {
    LOG(ERROR) << "invalid prism double array: " << file_path();
    Close();
    return false;
  }
  if (header->spelling_map) {
    const size_t map_offset = offset(header->spelling_map,
                                     offsetof(prism::Metadata, spelling_map));
    constexpr size_t items = offsetof(prism::SpellingMap, at);
    if (map_offset < array_offset + array_size * trie_->unit_size() ||
        map_offset % alignof(prism::SpellingMap) ||
        map_offset > file_size() - items ||
        header->num_spellings >
            (file_size() - map_offset - items) / sizeof(prism::SpellingMapItem) ||
        header->spelling_map->size != header->num_spellings) {
      LOG(ERROR) << "invalid prism spelling map: " << file_path();
      Close();
      return false;
    }
    spelling_map_ = header->spelling_map.get();
  }
  metadata_ = header;
  LOG(INFO) << "found double array image of size " << array_size << ".";
  trie_->set_array(header->double_array.get(), array_size);
  return true;
}

bool Prism::Save() {
  LOG(INFO) << "saving prism file: " << file_path();
  if (!trie_->total_size()) {
    LOG(ERROR) << "the trie has not been constructed!";
    return false;
  }
  return ShrinkToFit();
}
bool Prism::Build(const Syllabary& syllabary,
                  const Script* script,
                  uint32_t dict_file_checksum,
                  uint32_t schema_file_checksum) {
  // building double-array trie
  size_t num_syllables = syllabary.size();
  size_t num_spellings = script ? script->size() : syllabary.size();
  vector<const char*> keys(num_spellings);
  size_t key_id = 0;
  size_t map_size = 0;
  size_t max_key_length = 0;
  if (script) {
    for (auto it = script->begin(); it != script->end(); ++it, ++key_id) {
      keys[key_id] = it->first.c_str();
      max_key_length = (std::max)(max_key_length, it->first.length());
      map_size += it->second.size();
    }
  } else {
    for (auto it = syllabary.begin(); it != syllabary.end(); ++it, ++key_id) {
      keys[key_id] = it->c_str();
      max_key_length = (std::max)(max_key_length, it->length());
    }
  }
  if (0 != trie_->build(num_spellings, keys.data())) {
    LOG(ERROR) << "Error building double-array trie.";
    return false;
  }
  // creating prism file
  size_t array_size = trie_->size();
  size_t image_size = trie_->total_size();
  const size_t kDescriptorExtraSize = 12;
  size_t estimated_map_size =
      num_spellings * 12 +
      map_size * (4 + sizeof(prism::SpellingDescriptor) + kDescriptorExtraSize);
  const size_t kReservedSize = 1024;
  if (!Create(image_size + estimated_map_size + kReservedSize)) {
    LOG(ERROR) << "Error creating prism file '" << file_path() << "'.";
    return false;
  }
  // creating metadata
  auto* metadata = Allocate<prism::Metadata>();
  if (!metadata) {
    LOG(ERROR) << "Error creating metadata in file '" << file_path() << "'.";
    return false;
  }
  metadata->dict_file_checksum = dict_file_checksum;
  metadata->schema_file_checksum = schema_file_checksum;
  metadata->num_syllables = num_syllables;
  metadata->num_spellings = num_spellings;
  metadata->max_key_length = max_key_length;
  format_ = 5;
  spelling_map_ = nullptr;
  metadata_ = metadata;
  // alphabet
  {
    set<char> alphabet;
    for (size_t i = 0; i < num_spellings; ++i)
      for (const char* p = keys[i]; *p; ++p)
        alphabet.insert(*p);
    char* p = metadata->alphabet;
    set<char>::const_iterator c = alphabet.begin();
    for (; c != alphabet.end(); ++p, ++c)
      *p = *c;
    *p = '\0';
  }
  // saving double-array image
  char* array = Allocate<char>(image_size);
  if (!array) {
    LOG(ERROR) << "Error creating double-array image.";
    return false;
  }
  std::memcpy(array, trie_->array(), image_size);
  metadata->double_array = array;
  metadata->double_array_size = array_size;
  // building spelling map
  if (script) {
    map<string, SyllableId> syllable_to_id;
    SyllableId syll_id = 0;
    for (const auto& it : syllabary) {
      syllable_to_id[it] = syll_id++;
    }
    auto* spelling_map = CreateArray<prism::SpellingMapItem>(num_spellings);
    if (!spelling_map) {
      LOG(ERROR) << "Error creating spelling map.";
      return false;
    }
    auto i = script->begin();
    auto* item = spelling_map->begin();
    for (; i != script->end(); ++i, ++item) {
      size_t list_size = i->second.size();
      item->size = list_size;
      item->at = Allocate<prism::SpellingDescriptor>(list_size);
      if (!item->at) {
        LOG(ERROR) << "Error creating spelling descriptors.";
        return false;
      }
      auto j = i->second.begin();
      auto* desc = item->begin();
      for (; j != i->second.end(); ++j, ++desc) {
        desc->syllable_id = syllable_to_id[j->str];
        // 打包寫入 type + is_correction
        int32_t packed_type = static_cast<int32_t>(j->properties.type);
        if (j->properties.is_correction) {
          packed_type |= kTypeIsCorrectionMask;
        }
        desc->type = packed_type;
        desc->credibility = j->properties.credibility;
        if (!j->properties.tips.empty() &&
            !CopyString(j->properties.tips, &desc->tips)) {
          LOG(ERROR) << "Error creating spelling properties.";
          return false;
        }
      }
    }
    metadata->spelling_map = spelling_map;
    spelling_map_ = spelling_map;
  }
  // at last, complete the metadata
  std::strncpy(metadata->format, kPrismFormat,
               prism::Metadata::kFormatMaxLength);
  return true;
}

bool Prism::HasKey(std::string_view key) {
  if (key.empty())  // Darts reads a zero length as NUL-terminated; see GetValue
    return false;
  int value = trie_->exactMatchSearch<int>(key.data(), key.length());
  return value != -1;
}

bool Prism::GetValue(std::string_view key, int* value) const {
  // Darts reads a zero length as "NUL-terminated", which would run off a
  // default-constructed view and would resolve "zhong" for a zero-length view
  // of it. An empty key matches nothing.
  if (!value || key.empty())
    return false;
  int result = trie_->exactMatchSearch<int>(key.data(), key.length());
  if (result == -1) {
    return false;
  }
  *value = result;
  return true;
}

// Given a key, search all the keys in the tree that share
// a common prefix with that key.
void Prism::CommonPrefixSearch(std::string_view key, vector<Match>* result) {
  if (!result || key.empty())
    return;
  result->resize(key.length());
  size_t num_results = trie_->commonPrefixSearch(key.data(), &result->front(),
                                                 key.length(), key.length());
  result->resize(num_results);
}

void Prism::ExpandSearch(std::string_view key,
                         vector<Match>* result,
                         size_t limit) {
  if (!result)
    return;
  result->clear();
  size_t count = 0;
  size_t node_pos = 0;
  size_t key_pos = 0;
  const char* search_key = key.empty() ? "" : key.data();
  int ret = trie_->traverse(search_key, node_pos, key_pos, key.length());
  // key is not a valid path
  if (ret == -2)
    return;
  if (ret != -1) {
    result->push_back(Match{ret, key_pos});
    if (limit && ++count >= limit)
      return;
  }
  const char* alphabet = metadata_->alphabet;
  std::queue<node_t> q;
  q.emplace(node_pos, key_pos);
  while (!q.empty()) {
    const node_t node = q.front();
    q.pop();
    for (const char* c = alphabet; *c; ++c) {
      size_t next_node_pos = node.node_pos;
      size_t next_key_pos = 0;
      ret = trie_->traverse(c, next_node_pos, next_key_pos, 1);
      if (ret <= -2)
        continue;
      const size_t matched_length = node.key_length + next_key_pos;
      q.emplace(next_node_pos, matched_length);
      if (ret >= 0) {
        result->push_back(Match{ret, matched_length});
        if (limit && ++count >= limit)
          return;
      }
    }
  }
}

SpellingAccessor Prism::QuerySpelling(SyllableId spelling_id) {
  return SpellingAccessor(spelling_map_, spelling_id);
}

size_t Prism::array_size() const {
  return trie_->size();
}

size_t Prism::max_key_length() const {
  // The canonicalizer caps this value at the remaining input length.
  if (has_legacy_header())
    return (std::numeric_limits<size_t>::max)();
  return metadata_ ? metadata_->max_key_length : 0;
}

uint32_t Prism::dict_file_checksum() const {
  return metadata_ ? metadata_->dict_file_checksum : 0;
}

uint32_t Prism::schema_file_checksum() const {
  return metadata_ ? metadata_->schema_file_checksum : 0;
}

}  // namespace rime
