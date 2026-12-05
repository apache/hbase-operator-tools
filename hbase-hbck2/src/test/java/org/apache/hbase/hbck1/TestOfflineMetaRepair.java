/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.hbase.hbck1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.hbase.Cell;
import org.apache.hadoop.hbase.HBaseClassTestRule;
import org.apache.hadoop.hbase.HBaseTestingUtility;
import org.apache.hadoop.hbase.HConstants;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.RegionInfo;
import org.apache.hadoop.hbase.client.RegionInfoBuilder;
import org.apache.hadoop.hbase.client.Scan;
import org.apache.hadoop.hbase.client.TableDescriptor;
import org.apache.hadoop.hbase.regionserver.HRegion;
import org.apache.hadoop.hbase.regionserver.RegionScanner;
import org.apache.hadoop.hbase.testclassification.MediumTests;
import org.apache.hadoop.hbase.testclassification.MiscTests;
import org.apache.hadoop.hbase.util.Bytes;
import org.apache.hadoop.hbase.util.CommonFSUtils;
import org.apache.hadoop.hbase.util.FSTableDescriptors;
import org.apache.hbase.HBCKMetaTableAccessor;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.rules.TestName;

/**
 * Tests {@link HBaseFsck#rebuildMeta()}, the work behind {@link OfflineMetaRepair}.
 */
@Category({ MiscTests.class, MediumTests.class })
public class TestOfflineMetaRepair {
  @ClassRule
  public static final HBaseClassTestRule CLASS_RULE =
    HBaseClassTestRule.forClass(TestOfflineMetaRepair.class);

  private static final HBaseTestingUtility TEST_UTIL = new HBaseTestingUtility();
  private static final byte[] FAMILY = Bytes.toBytes("f");

  @Rule
  public TestName testName = new TestName();

  @BeforeClass
  public static void beforeClass() throws Exception {
    TEST_UTIL.startMiniCluster();
  }

  @AfterClass
  public static void afterClass() throws Exception {
    TEST_UTIL.shutdownMiniCluster();
  }

  @Test
  public void testRebuildMetaKeepsUserRegions() throws Exception {
    TableName tableName = TableName.valueOf(testName.getMethodName());
    byte[][] splits = new byte[][] { Bytes.toBytes("b"), Bytes.toBytes("c"), Bytes.toBytes("d") };
    TEST_UTIL.createTable(tableName, FAMILY, splits);
    List<RegionInfo> before =
      HBCKMetaTableAccessor.getTableRegions(TEST_UTIL.getConnection(), tableName);
    assertEquals(splits.length + 1, before.size());

    // OfflineMetaRepair runs against a stopped HBase. HBase is left down afterwards: a master
    // started on a rebuilt meta waits for the operator to assign hbase:namespace with HBCK2.
    TEST_UTIL.shutdownMiniHBaseCluster();
    Configuration conf = TEST_UTIL.getConfiguration();
    try (HBaseFsck fsck = new HBaseFsck(conf)) {
      assertTrue(fsck.rebuildMeta());
    }

    Set<String> after = readRegionsFromMeta(conf, tableName);
    assertEquals(before.size(), after.size());
    for (RegionInfo region : before) {
      assertTrue("Missing region " + region.getEncodedName() + " in rebuilt meta",
        after.contains(region.getEncodedName()));
    }
  }

  /** Returns encoded names of <code>tableName</code>'s regions, read offline from hbase:meta. */
  private static Set<String> readRegionsFromMeta(Configuration conf, TableName tableName)
    throws IOException {
    Path rootDir = CommonFSUtils.getRootDir(conf);
    FileSystem fs = rootDir.getFileSystem(conf);
    Path metaDir = CommonFSUtils.getTableDir(rootDir, TableName.META_TABLE_NAME);
    TableDescriptor metaDescriptor = new FSTableDescriptors(conf).get(TableName.META_TABLE_NAME);
    HRegion meta = HRegion.openReadOnlyFileSystemHRegion(conf, fs, metaDir,
      RegionInfoBuilder.FIRST_META_REGIONINFO, metaDescriptor);
    Set<String> regions = new HashSet<>();
    try (RegionScanner scanner =
      meta.getScanner(new Scan().addColumn(HConstants.CATALOG_FAMILY,
        HConstants.REGIONINFO_QUALIFIER))) {
      List<Cell> cells = new ArrayList<>();
      boolean more;
      do {
        more = scanner.next(cells);
        for (Cell cell : cells) {
          RegionInfo info = RegionInfo.parseFromOrNull(cell.getValueArray(),
            cell.getValueOffset(), cell.getValueLength());
          if (info != null && info.getTable().equals(tableName)) {
            regions.add(info.getEncodedName());
          }
        }
        cells.clear();
      } while (more);
    } finally {
      meta.close();
    }
    return regions;
  }

  @Test
  public void testRebuildMetaRefusesWhenNoRegionsFound() throws Exception {
    Configuration conf = new Configuration(TEST_UTIL.getConfiguration());
    Path emptyRoot = TEST_UTIL.getDataTestDirOnTestFS(testName.getMethodName());
    FileSystem fs = emptyRoot.getFileSystem(conf);
    assertTrue(fs.mkdirs(new Path(emptyRoot, HConstants.BASE_NAMESPACE_DIR)));
    conf.set(HConstants.HBASE_DIR, emptyRoot.toString());

    try (HBaseFsck fsck = new HBaseFsck(conf)) {
      assertFalse(fsck.rebuildMeta());
    }
    // Nothing may be sidelined or created when the rebuild is refused.
    assertFalse(fs.exists(new Path(emptyRoot, HConstants.HBCK_SIDELINEDIR_NAME)));
  }
}
