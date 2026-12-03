import { NativeModules, Platform, Share } from 'react-native';

const { AnnexurePdfModule, AnnexureVerificationModule } = NativeModules;

export const DEFAULT_DWA_NO = '0228 | B31/SEE(IT)/EE(IT-4)/AEE3/76452/1/2026-2027';
export const DEFAULT_DWA_DATE = '02 JUL 2026';

export interface StationAnnexureItem {
  substationName: string;
  officeDescription?: string;
  address?: string;
  voltageClass?: string;
  zone?: string;
  circle?: string;
}

export interface AnnexureOptions {
  substationName?: string;
  officeDescription?: string;
  stations?: StationAnnexureItem[];
  dwaNo?: string;
  date?: string;
  engineerName?: string;
  division?: string;
  circle?: string;
  zone?: string;
}

export interface AnnexureGenerateResult {
  success: boolean;
  filePath: string;
  fileName: string;
  contentUri?: string;
  fileSize?: number;
  pageCount?: number;
}

export interface AnnexureDownloadResult {
  success: boolean;
  filePath: string;
  fileName: string;
  message: string;
  pageCount?: number;
}

export interface AnnexureVerifyResult {
  verified: boolean;
  hasSeal?: boolean;
  hasSignature?: boolean;
  detectionEngine?: string;
  signatureConfidence?: number;
  sealConfidence?: number;
  stationName?: string;
  totalBluePixels?: number;
  bestWindowBluePixels?: number;
  clusterWidth?: number;
  clusterHeight?: number;
  activeSubCells?: number;
  message: string;
}

/**
 * Returns true if the given file category represents Annexure-11.
 */
export function isAnnexureFileType(
  fileTypeId?: number | null,
  fileTypeName?: string | null,
): boolean {
  if (Number(fileTypeId) === 7) return true;
  const norm = (fileTypeName || '').toLowerCase();
  return norm.includes('annexure');
}

/**
 * Runs on-device ML Kit OCR + blue KPTCL station seal verification on a captured Annexure-11 photo.
 * Verifies:
 * 1. The document is an Annexure-11 Work Completion Certificate.
 * 2. It matches the target station.
 * 3. A blue KPTCL office seal (and accompanying signature) is present below clause b.
 * Throws an Error with a user-facing reason if verification fails.
 */
export async function verifyAnnexurePhoto(
  imageUri: string,
  station?: {
    Station?: string;
    Zone?: string;
    Circle?: string;
    ExcelDataId?: number;
  },
): Promise<AnnexureVerifyResult> {
  if (Platform.OS !== 'android' || !AnnexureVerificationModule?.verifyAnnexurePhoto) {
    throw new Error(
      'Annexure verification module is unavailable on this build. Please update or rebuild the Android app.',
    );
  }

  try {
    const res = await AnnexureVerificationModule.verifyAnnexurePhoto(imageUri, {
      stationName: station?.Station || '',
      zone: station?.Zone || '',
      circle: station?.Circle || '',
      excelDataId: station?.ExcelDataId || 0,
    });
    if (!res?.verified) {
      throw new Error(
        res?.message || 'Annexure-11 verification failed. Please retake a clear photo showing the signed and sealed document.',
      );
    }
    return res;
  } catch (err: any) {
    throw new Error(
      err?.message || 'Annexure-11 verification failed. Ensure the station matches and the blue KPTCL seal is clearly visible.',
    );
  }
}

/**
 * Returns formatted today's date in DD/MM/YYYY
 */
export function getFormattedToday(): string {
  const now = new Date();
  const day = String(now.getDate()).padStart(2, '0');
  const month = String(now.getMonth() + 1).padStart(2, '0');
  const year = now.getFullYear();
  return `${day}/${month}/${year}`;
}

/**
 * Formats station name for bracket display: e.g. "Chandra Layout" -> "Chandra Layout Sub-Station"
 */
export function formatStationBracketName(stationName?: string): string {
  if (!stationName) return 'Sub-Station';
  const clean = stationName.trim().replace(/\s+(sub[- ]?station)$/i, '').trim();
  return `${clean} Sub-Station`;
}

/**
 * Formats office description combining address and station name in brackets:
 * e.g. "Office of the Assistant Engineer... Bengaluru-560040 (Chandra Layout Sub-Station)"
 */
export function formatOfficeDescription(address?: string, stationName?: string): string {
  const cleanAddress = (address || '').trim();
  const cleanStation = (stationName || '').trim();
  const bracketPart = formatStationBracketName(cleanStation);

  if (cleanAddress && cleanStation) {
    if (cleanAddress.includes(`(${bracketPart})`)) {
      return cleanAddress;
    }
    return `${cleanAddress} (${bracketPart})`;
  } else if (cleanAddress) {
    return cleanAddress;
  } else if (cleanStation) {
    return `${cleanStation} (${bracketPart})`;
  }
  return '.....................................';
}

/**
 * Formats the subject office text by placing Zone and Circle before the office description.
 */
export function formatSubjectOfficeText(
  officeDesc?: string,
  zone?: string,
  circle?: string,
): string {
  const cleanZone = (zone || '').trim();
  const cleanCircle = (circle || '').trim();
  const cleanOffice = (officeDesc || '').trim();
  return [cleanZone, cleanCircle, cleanOffice].filter(Boolean).join(', ');
}

function buildPayload(options: AnnexureOptions) {
  const stationsPayload =
    options.stations && options.stations.length > 0
      ? options.stations.map(s => ({
          substationName: s.substationName || 'Substation',
          officeDescription:
            s.officeDescription || formatOfficeDescription(s.address, s.substationName),
          zone: s.zone || '',
          circle: s.circle || '',
        }))
      : undefined;

  return {
    substationName:
      options.substationName || stationsPayload?.[0]?.substationName || 'Substation',
    officeDescription: options.officeDescription || '',
    stations: stationsPayload,
    dwaNo: options.dwaNo || DEFAULT_DWA_NO,
    date: options.date || DEFAULT_DWA_DATE,
    engineerName: options.engineerName || '',
    division: options.division || '',
    circle: options.circle || stationsPayload?.[0]?.circle || '',
    zone: options.zone || stationsPayload?.[0]?.zone || '',
  };
}

/**
 * Generates official Annexure-11 PDF
 */
export async function generateAnnexurePdf(options: AnnexureOptions): Promise<AnnexureGenerateResult> {
  const payload = buildPayload(options);

  if (Platform.OS === 'android' && AnnexurePdfModule?.generateAnnexurePdf) {
    return await AnnexurePdfModule.generateAnnexurePdf(payload);
  }

  throw new Error('Annexure PDF generation is currently supported on Android.');
}

/**
 * Saves Annexure-11 PDF directly into the device's public Downloads directory
 */
export async function downloadAnnexurePdf(options: AnnexureOptions): Promise<AnnexureDownloadResult> {
  const payload = buildPayload(options);

  if (Platform.OS === 'android' && AnnexurePdfModule?.downloadAnnexurePdf) {
    return await AnnexurePdfModule.downloadAnnexurePdf(payload);
  }

  throw new Error('Annexure PDF download is currently supported on Android.');
}

/**
 * Shares Annexure-11 PDF via native system share sheet (WhatsApp, Email, etc.)
 */
export async function shareAnnexurePdf(options: AnnexureOptions): Promise<boolean> {
  const payload = buildPayload(options);

  if (Platform.OS === 'android' && AnnexurePdfModule?.shareAnnexurePdf) {
    return await AnnexurePdfModule.shareAnnexurePdf(payload);
  }

  // Fallback for non-Android / environments without native module
  const officeDesc = payload.officeDescription || payload.substationName;
  const subjectOfficeText = formatSubjectOfficeText(
    officeDesc,
    payload.zone,
    payload.circle,
  );
  const message = [
    'Annexure - 11',
    'Work Completion Certificate for Part-1 Portion',
    'Part-1: Implementation of Resilient Network Architecture across KPTCL Substations and the establishment of a Central Command Control Center at corporate office.',
    '',
    'To',
    'The Superintending Engineer (IT),',
    'Corporate Office, KPTCL,',
    'Indhana Bhavan, Racecourse Road, Bengaluru-09.',
    '',
    `Sub: Work Completion Certificate for the office of ${subjectOfficeText}`,
    `Ref:DWA No: ${payload.dwaNo}`,
    `Dated: ${payload.date}`,
    '',
    'The firm have supplied the Bill of materials as required for Implementation of Resilient Network Architecture for KPTCL Substations',
    '',
    'a. The firm have successfully Implemented Resilient Network Architecture with Secured Structured Cabling and LAN Networking along with necessary cables & other consumables as per Part -1 portion of Sub Total - C of Price Schedule clause 4',
    'b. The firm have successfully installed, Tested and commissioned as per Part-1 portion of Sub Total - D of Price schedule clause 4',
    '',
    'Signature',
    'Substation In charge / JE / AE',
  ].join('\n');

  await Share.share({
    title: `Annexure-11 Work Completion Certificate - ${payload.substationName}`,
    message,
  });
  return true;
}

/**
 * Opens Annexure-11 PDF in the device's default PDF viewer
 */
export async function viewAnnexurePdf(options: AnnexureOptions): Promise<boolean> {
  const payload = buildPayload(options);

  if (Platform.OS === 'android' && AnnexurePdfModule?.viewAnnexurePdf) {
    return await AnnexurePdfModule.viewAnnexurePdf(payload);
  }

  throw new Error('Annexure PDF viewing is currently supported on Android.');
}

/**
 * Triggers native system PrintManager dialog for printing or saving to PDF
 */
export async function printAnnexure(options: AnnexureOptions): Promise<boolean> {
  const payload = buildPayload(options);

  if (Platform.OS === 'android' && AnnexurePdfModule?.printAnnexure) {
    return await AnnexurePdfModule.printAnnexure(payload);
  }

  throw new Error('Annexure Print is currently supported on Android.');
}
