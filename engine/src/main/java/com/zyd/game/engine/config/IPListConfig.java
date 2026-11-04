package com.zyd.game.engine.config;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

import com.zyd.game.engine.api.log.EngineLogger;

/**
 * IP列表配置，从文件加载IP地址集合，用于IP黑白名单。
 * <p>
 * 支持文件变更后自动重新加载（通过检查文件最后修改时间）。
 */
public class IPListConfig {

	private final String fileName;
	private Set<String> ipSet;

	IPListConfig(String filePath, String strIpFile) {
		this.fileName = strIpFile == null ? null : filePath + File.separator + strIpFile;
		this.reload();
	}

	public void reload() {
		if (this.fileName == null) {
			// "没配"与"配了但文件不存在"必须可区分：前者不是问题（名单就是空的），
			// 后者是配置写错了。过去两者都会拼出 "...\null" 并打一条 WARN，
			// 于是"没配"看起来像"配错了"。
			this.ipSet = new HashSet<>();
			return;
		}
		File ipFile = new File(fileName);
		if (!ipFile.exists() || !ipFile.isFile()) {
			EngineLogger.defaultLog.warn("<IPListConfig> ip file not exist or not a file! file={}", ipFile.getAbsolutePath());
			this.ipSet = new HashSet<>();
			return;
		}
		Set<String> ipSet = new HashSet<>();
		try (BufferedReader br = new BufferedReader(new FileReader(ipFile))) {
			String line = null;
			while ((line = br.readLine()) != null) {
				line = line.trim();
				if (!line.isEmpty()) {
					addIP(line, ipSet);
				}
			}
		} catch (IOException e) {
			EngineLogger.defaultLog.error("<IPListConfig> load ip file error! file={}", ipFile.getAbsolutePath(), e);
		}
		this.ipSet = ipSet;
	}
	
	private static void addIP(String ip, Set<String> ipSet) {
		if (ip.contains("-")) {
			int[][] array = ipString2IntArray(ip);
			if (array == null) {
				return;
			}
			StringBuilder sb = new StringBuilder();
			for (int i0 = array[0][0]; i0 <= array[0][1]; i0++) {
				String s0 = String.valueOf(i0);
				for (int i1 = array[1][0]; i1 <= array[1][1]; i1++) {
					String s1 = String.valueOf(i1);
					for (int i2 = array[2][0]; i2 <= array[2][1]; i2++) {
						String s2 = String.valueOf(i2);
						for (int i3 = array[3][0]; i3 <= array[3][1]; i3++) {
							String s3 = String.valueOf(i3);
							sb.setLength(0);
							sb.append(s0).append('.').append(s1).append('.').append(s2).append('.').append(s3);
							ipSet.add(sb.toString());
						}
					}
				}
			}
		} else {
			ipSet.add(ip);
		}
	}
	
	private static int[][] ipString2IntArray(String ip) {
		String[] arrS0 = ip.split("\\.");
		if (arrS0.length != 4) {
			EngineLogger.defaultLog.warn("<IPListConfig> not an ip! ip={}", ip);
			return null;
		}
		int[][] resultArray = new int[4][2];
		for (int i = 0; i < arrS0.length; i++) {
			String s0 = arrS0[i];
			String[] arrSS0 = s0.split("-");
			int a = Integer.parseInt(arrSS0[0]);  
			int b  = arrSS0.length > 1 ? Integer.parseInt(arrSS0[1]) : a;
			resultArray[i][0] = Math.min(a, b);
			resultArray[i][1] = Math.max(a, b);
		}
		return resultArray;
	}

	public boolean isInIPList(String ip) {
		return ipSet.contains(ip);
	}
}