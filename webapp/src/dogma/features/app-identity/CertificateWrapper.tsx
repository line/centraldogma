import {
  IconButton,
  Popover,
  PopoverArrow,
  PopoverBody,
  PopoverCloseButton,
  PopoverContent,
  PopoverHeader,
  PopoverTrigger,
  Text,
} from '@chakra-ui/react';
import { MdArrowDropDown } from 'react-icons/md';

export const CertificateWrapper = ({ certificateId }: { certificateId: string }) => {
  return (
    <Popover placement="bottom">
      <PopoverTrigger>
        <IconButton aria-label="View certificate" icon={<MdArrowDropDown />} variant="ghost" size="sm" />
      </PopoverTrigger>
      <PopoverContent minWidth="max-content">
        <PopoverHeader pt={4} fontWeight="bold" border={0}>
          Certificate ID
        </PopoverHeader>
        <PopoverArrow />
        <PopoverCloseButton />
        <PopoverBody>
          <Text>{certificateId}</Text>
        </PopoverBody>
      </PopoverContent>
    </Popover>
  );
};
