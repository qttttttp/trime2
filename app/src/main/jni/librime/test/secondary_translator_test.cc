#include <gtest/gtest.h>
#include <fstream>
#include <rime/common.h>
#include <rime/dict/dict_compiler.h>
#include <rime/dict/dictionary.h>
#include <rime/lever/deployment_tasks.h>
#include <rime/service.h>

class SecondaryTranslatorTest : public ::testing::Test {
 protected:
  void SetUp() override { RemovePrisms(); }
  void TearDown() override { RemovePrisms(); }

  void RemovePrisms() {
    for (const auto* suffix : {"main", "secondary", "raw", "reverse", "legacy",
                               "unused", "lua", "only", "empty_main", "invalid",
                               "api", "inherited"}) {
      rime::Prism prism(rime::path{rime::string("secondary_translator_test_") +
                                   suffix + ".prism.bin"});
      prism.Remove();
    }
    std::filesystem::remove(
        rime::path{"secondary_translator_test_api_rules.yaml"});
  }

  void ExpectPrism(const rime::string& suffix,
                   const rime::string& spelling,
                   const rime::string& absent) {
    rime::Prism prism(rime::path{"secondary_translator_test_" + suffix +
                                 ".prism.bin"});
    ASSERT_TRUE(prism.Load());
    EXPECT_TRUE(prism.HasKey(spelling));
    EXPECT_FALSE(prism.HasKey(absent));
  }

  bool Deploy(const char* schema) {
    rime::SchemaUpdate update(rime::path{rime::string(schema) + ".schema.yaml"});
    return update.Run(&rime::Service::instance().deployer());
  }
};

TEST_F(SecondaryTranslatorTest, DeploysOnlyEnabledOptedInDictionaries) {
  ASSERT_TRUE(Deploy("secondary_translator_test"));
  ExpectPrism("main", "main_zhong", "secondary_zhong");
  ExpectPrism("secondary", "secondary_zhong", "main_zhong");
  ExpectPrism("raw", "zhong", "main_zhong");
  ExpectPrism("reverse", "reverse_zhong", "main_zhong");
  for (const auto* suffix : {"legacy", "unused", "lua"}) {
    EXPECT_FALSE(std::filesystem::exists(rime::path{
        rime::string("secondary_translator_test_") + suffix + ".prism.bin"}));
  }
}

TEST_F(SecondaryTranslatorTest, DeploysWithoutMainDictionary) {
  ASSERT_TRUE(Deploy("secondary_translator_only_test"));
  ExpectPrism("only", "zhong", "main_zhong");
}

TEST_F(SecondaryTranslatorTest, PreservesHelperSchemaWithoutEngine) {
  ASSERT_TRUE(Deploy("secondary_translator_helper_test"));
  ExpectPrism("main", "main_zhong", "zhong");
}

TEST_F(SecondaryTranslatorTest, DeploysWithEmptyMainDictionary) {
  ASSERT_TRUE(Deploy("secondary_translator_empty_main_test"));
  ExpectPrism("empty_main", "zhong", "main_zhong");
}

TEST_F(SecondaryTranslatorTest, UsesInheritedAndPatchedRules) {
  ASSERT_TRUE(Deploy("secondary_translator_inherited_test"));
  ExpectPrism("inherited", "patched_zhong", "main_zhong");
}

TEST_F(SecondaryTranslatorTest, RejectsNonListAlgebra) {
  EXPECT_FALSE(Deploy("secondary_translator_invalid_test"));
  EXPECT_FALSE(std::filesystem::exists(
      rime::path{"secondary_translator_test_invalid.prism.bin"}));
}

TEST_F(SecondaryTranslatorTest, PreservesOriginalCompileEntryAndIncrementalBuild) {
  const rime::path prism_path{"secondary_translator_test_api.prism.bin"};
  rime::Dictionary dict(
      "dictionary_test", {},
      {rime::New<rime::Table>(rime::path{"dictionary_test.table.bin"})},
      rime::New<rime::Prism>(prism_path));
  rime::DictCompiler compiler(&dict);
  const rime::path schema_path{"secondary_translator_test.schema.yaml"};
  ASSERT_TRUE(compiler.Compile(schema_path));
  ExpectPrism("api", "main_zhong", "secondary_zhong");
  auto modified = std::filesystem::last_write_time(prism_path);
  ASSERT_TRUE(compiler.Compile(schema_path));
  EXPECT_EQ(modified, std::filesystem::last_write_time(prism_path));
}

TEST_F(SecondaryTranslatorTest, RebuildsPrismWhenSecondaryRulesChange) {
  const rime::path rules_path{"secondary_translator_test_api_rules.yaml"};
  rime::Dictionary dict(
      "dictionary_test", {},
      {rime::New<rime::Table>(rime::path{"dictionary_test.table.bin"})},
      rime::New<rime::Prism>(
          rime::path{"secondary_translator_test_api.prism.bin"}));
  rime::DictCompiler compiler(&dict);
  for (const auto* spelling : {"first_zhong", "second_zhong"}) {
    {
      std::ofstream rules(rules_path);
      rules << "secondary:\n  algebra:\n    - xform/^zhong$/" << spelling
            << "/\n";
      ASSERT_TRUE(rules.good());
    }
    ASSERT_TRUE(compiler.Compile(rules_path, "secondary/algebra"));
    ExpectPrism("api", spelling, "zhong");
  }
  ExpectPrism("api", "second_zhong", "first_zhong");
}
