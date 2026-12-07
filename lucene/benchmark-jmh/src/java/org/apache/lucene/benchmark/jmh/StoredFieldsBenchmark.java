/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.lucene.benchmark.jmh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.lucene.codecs.lucene104.Lucene104Codec;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.store.MMapDirectory;
import org.apache.lucene.util.IOUtils;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Compares reading two small stored fields with reading the full document. A large binary payload
 * between the small fields spans multiple compressed sub-blocks.
 *
 * <p>Build the benchmark and generate the input indexes before running JMH.
 *
 * <pre>{@code
 * ./gradlew :lucene:benchmark-jmh:assemble
 * benchmark_dir=lucene/benchmark-jmh/build/benchmarks
 * index_dir=$(mktemp -d)
 * java -cp "$benchmark_dir/*" org.apache.lucene.benchmark.jmh.StoredFieldsBenchmark "$index_dir"
 * java -cp "$benchmark_dir/*" org.openjdk.jmh.Main StoredFieldsBenchmark -p indexRoot="$index_dir"
 * }</pre>
 *
 * <p>For a comparison across Lucene revisions, build this same benchmark against each revision and
 * pass the same absolute index directory to both runs. Generate the indexes with the older revision
 * so both versions can read them.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
public class StoredFieldsBenchmark {
  private static final int DOC_COUNT = 64;
  private static final Set<String> SELECTED_FIELDS = Set.of("title", "id");

  public enum Layout {
    UNSLICED,
    SLICED
  }

  @Param public Lucene104Codec.Mode codecMode;

  @Param public Layout layout;

  @Param({"stored-fields-indexes"})
  public String indexRoot;

  private MMapDirectory directory;
  private DirectoryReader reader;
  private StoredFields storedFields;
  private final int[] docOrder = new int[DOC_COUNT];
  private int nextDocIndex;

  /** Builds each index once. Use the resulting directory for all Lucene versions under test. */
  public static void main(String[] args) throws IOException {
    if (args.length != 1) {
      throw new IllegalArgumentException("Usage: StoredFieldsBenchmark <indexRoot>");
    }
    Path root = Files.createDirectories(Path.of(args[0]));
    for (Lucene104Codec.Mode mode : Lucene104Codec.Mode.values()) {
      for (Layout layout : Layout.values()) {
        buildIndex(root, mode, layout);
      }
    }
  }

  private static void buildIndex(Path root, Lucene104Codec.Mode mode, Layout layout)
      throws IOException {
    // Use the Lucene90StoredFieldsFormat chunk sizes here so this benchmark also compiles
    // against revisions where the constants are private.
    int chunkSize =
        switch (mode) {
          case BEST_SPEED -> 80 * 1024;
          case BEST_COMPRESSION -> 480 * 1024;
        };
    // The writer flushes at chunkSize and slices at 2 * chunkSize. Both layouts get one
    // document per chunk, so the timed reads isolate skipping within a document.
    int payloadLength = layout == Layout.UNSLICED ? chunkSize : 5 * chunkSize / 2;
    byte[] payload = new byte[payloadLength];
    Random random = new Random(16660);
    Path path = Files.createDirectory(indexPath(root, mode, layout));
    IndexWriterConfig config =
        new IndexWriterConfig()
            .setCodec(new Lucene104Codec(mode))
            .setUseCompoundFile(false)
            .setMergePolicy(NoMergePolicy.INSTANCE);
    try (var directory = new MMapDirectory(path);
        var writer = new IndexWriter(directory, config)) {
      for (int docId = 0; docId < DOC_COUNT; docId++) {
        random.nextBytes(payload);
        // Repeat half of each group to give both codecs a mix of literals and matches.
        for (int offset = 0; offset + 128 <= payload.length; offset += 128) {
          System.arraycopy(payload, offset, payload, offset + 64, 64);
        }
        Document document = new Document();
        document.add(new StoredField("title", "title " + docId));
        document.add(new StoredField("payload", payload));
        document.add(new StoredField("id", Integer.toString(docId)));
        writer.addDocument(document);
      }
    }
  }

  private static Path indexPath(Path root, Lucene104Codec.Mode mode, Layout layout) {
    return root.resolve(mode.name() + "-" + layout.name());
  }

  @Setup
  public void setup() throws IOException {
    directory = new MMapDirectory(indexPath(Path.of(indexRoot), codecMode, layout));
    reader = DirectoryReader.open(directory);
    if (reader.maxDoc() != DOC_COUNT) {
      throw new IllegalStateException("Unexpected document count: " + reader.maxDoc());
    }
    storedFields = reader.storedFields();
    Document first = storedFields.document(0, SELECTED_FIELDS);
    if (first.getFields().size() != 2
        || "title 0".equals(first.get("title")) == false
        || "0".equals(first.get("id")) == false) {
      throw new IllegalStateException("Unexpected stored fields: " + first);
    }

    Random random = new Random(42);
    for (int i = 0; i < docOrder.length; i++) {
      docOrder[i] = i;
    }
    for (int i = docOrder.length - 1; i > 0; i--) {
      int other = random.nextInt(i + 1);
      int docId = docOrder[i];
      docOrder[i] = docOrder[other];
      docOrder[other] = docId;
    }
  }

  @TearDown
  public void tearDown() throws IOException {
    IOUtils.close(reader, directory);
  }

  private int nextDocId() {
    int docId = docOrder[nextDocIndex];
    nextDocIndex = (nextDocIndex + 1) % DOC_COUNT;
    return docId;
  }

  @Benchmark
  public Document selectedFields() throws IOException {
    return storedFields.document(nextDocId(), SELECTED_FIELDS);
  }

  @Benchmark
  public Document allFields() throws IOException {
    return storedFields.document(nextDocId());
  }
}
